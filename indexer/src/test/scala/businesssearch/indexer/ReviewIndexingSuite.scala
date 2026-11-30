package businesssearch.indexer

import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import org.apache.spark.sql.Row
import org.apache.spark.sql.catalyst.expressions.GenericRowWithSchema
import org.apache.spark.sql.types.{StringType, StructField, StructType}
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.utility.{DockerImageName, MountableFile}

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files, Path, Paths}
import java.sql.DriverManager
import java.time.Duration
import scala.jdk.CollectionConverters._

/** The writer against a real MySQL (same schema as docker-compose) and OpenSearch (same index template).
  * Needs Docker. Every test uses its own business ids.
  */
class ReviewIndexingSuite extends munit.FunSuite {
  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")

  private def repoFile(relative: String): Path = {
    val file = Paths.get(sys.props.getOrElse("business-search.root", "..")).resolve(relative).toAbsolutePath.normalize
    require(Files.isRegularFile(file), s"$file not found (is the business-search.root system property set?)")
    file
  }

  private val mysql = new MySQLContainer(DockerImageName.parse("mysql:8.4.13"))
    .withDatabaseName("yelp")
    .withUsername("root")
    .withPassword("root")
    .withCopyFileToContainer(MountableFile.forHostPath(repoFile("docker/mysql/init/01-schema.sql")), "/docker-entrypoint-initdb.d/01-schema.sql")

  private val opensearch = {
    val c = new GenericContainer(DockerImageName.parse("opensearchproject/opensearch:3.10.0"))
    c.withEnv("discovery.type", "single-node")
    c.withEnv("DISABLE_SECURITY_PLUGIN", "true")
    c.withEnv("DISABLE_INSTALL_DEMO_CONFIG", "true")
    c.withEnv("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m")
    c.withExposedPorts(9200)
    c.waitingFor(Wait.forHttp("/_cluster/health?wait_for_status=yellow").forPort(9200).forStatusCode(200))
    c.withStartupTimeout(Duration.ofMinutes(3))
    c
  }

  private val http = HttpClient.newHttpClient()
  private val json = new ObjectMapper()
  private val Index = "businesses"

  private def osUrl = s"http://${opensearch.getHost}:${opensearch.getMappedPort(9200)}"

  private def request(method: String, path: String, body: String = ""): (Int, JsonNode) = {
    val publisher = if (body.isEmpty) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body)
    val req = HttpRequest.newBuilder(URI.create(osUrl + path)).header("Content-Type", "application/json").method(method, publisher).build()
    val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
    (resp.statusCode(), json.readTree(resp.body()))
  }

  override def beforeAll(): Unit = {
    mysql.start()
    opensearch.start()
    val template = new String(Files.readAllBytes(repoFile("docker/opensearch/business-template.json")))
    val (status, body) = request("PUT", "/_index_template/businesses", template)
    assertEquals(status, 200, body.toString)
  }

  override def afterAll(): Unit = {
    opensearch.stop()
    mysql.stop()
  }

  private def reviewTexts(max: Int = 100) = new MySqlReviewTexts(mysql.getJdbcUrl, "root", "root", max)

  private def writer(max: Int = 100) = new OpenSearchBulkWriter(osUrl, Index, bulkSize = 2, reviewTexts(max))

  private def sql(statements: String*): Unit = {
    val conn = DriverManager.getConnection(mysql.getJdbcUrl, "root", "root")
    try statements.foreach(s => conn.createStatement().executeUpdate(s))
    finally conn.close()
  }

  private def addReview(id: String, business: String, user: String, text: String, updatedAt: String): Unit = {
    val value = Option(text).map(t => s"'$t'").getOrElse("NULL")
    sql(s"""INSERT INTO review (review_id, business_id, user_id, stars, text, created_at, updated_at)
            VALUES ('$id', '$business', '$user', 4, $value, '2026-11-01 10:00:00', '$updatedAt')""")
  }

  private val schema = StructType(Seq("business_id", "action", "document").map(StructField(_, StringType)))

  private def row(id: String, action: String, document: String = null): Row =
    new GenericRowWithSchema(Array[Any](id, action, document), schema)

  private def doc(id: String, name: String) =
    s"""{"business_id":"$id","name":"$name","location":{"lat":37.78,"lon":-122.40},"review_count":0,"is_open":true}"""

  private def source(id: String): Option[JsonNode] = {
    val (status, body) = request("GET", s"/$Index/_doc/$id")
    if (status == 404) None else Some(body.path("_source"))
  }

  private def texts(node: JsonNode): List[String] = node.path("review_text").elements().asScala.map(_.asText()).toList

  private def search(text: String): List[String] = {
    request("POST", s"/$Index/_refresh")
    val (_, body) = request("POST", s"/$Index/_search", s"""{"query":{"match":{"review_text":"$text"}}}""")
    body.path("hits").path("hits").elements().asScala.map(_.path("_id").asText()).toList.sorted
  }

  // --------------------------------------------------------------- tests --

  test("MySqlReviewTexts: newest first, capped per business, reviews without text skipped") {
    addReview("t-1", "tx-1", "u-1", "oldest", "2026-11-01 10:00:00")
    addReview("t-2", "tx-1", "u-2", "middle", "2026-11-02 10:00:00")
    addReview("t-3", "tx-1", "u-3", "newest", "2026-11-03 10:00:00")
    addReview("t-4", "tx-1", "u-4", null, "2026-11-04 10:00:00")
    addReview("t-5", "tx-1", "u-5", "   ", "2026-11-05 10:00:00")
    addReview("t-6", "tx-2", "u-1", "other business", "2026-11-01 10:00:00")

    assertEquals(
      reviewTexts(max = 2).load(Seq("tx-1", "tx-2", "tx-none", "tx-1")),
      Map("tx-1" -> List("newest", "middle"), "tx-2" -> List("other business"))
    )
    assertEquals(reviewTexts().load(Nil), Map.empty[String, Seq[String]])
  }

  test("index writes the document with its review text, and it is searchable") {
    addReview("i-1", "ix-1", "u-1", "Silky carbonara and a quiet room", "2026-11-01 10:00:00")
    val counts = writer().write(Iterator(row("ix-1", "index", doc("ix-1", "Trattoria")), row("ix-2", "index", doc("ix-2", "No Reviews"))))

    assertEquals(counts, OpenSearchBulkWriter.Counts(indexed = 2, deleted = 0, refreshed = 0))
    assertEquals(source("ix-1").map(texts), Some(List("Silky carbonara and a quiet room")))
    assertEquals(source("ix-2").map(_.has("review_text")), Some(false))
    assertEquals(search("carbonara"), List("ix-1"))
  }

  test("reviews replaces only review_text: edits show, deleted text disappears, other fields stay") {
    addReview("u-r1", "ux-1", "u-1", "Too noisy", "2026-11-01 10:00:00")
    writer().write(Iterator(row("ux-1", "index", doc("ux-1", "Bistro"))))
    assertEquals(search("noisy"), List("ux-1"))

    // The user edits the review; the indexer only sees the review event.
    sql("UPDATE review SET text = 'Calm on a weekday', updated_at = '2026-11-02 10:00:00' WHERE review_id = 'u-r1'")
    writer().write(Iterator(row("ux-1", "reviews")))
    assertEquals(source("ux-1").map(texts), Some(List("Calm on a weekday")))
    assertEquals(source("ux-1").map(_.path("name").asText()), Some("Bistro"))
    assertEquals(search("noisy"), Nil)
    assertEquals(search("weekday"), List("ux-1"))

    // Then deletes it.
    sql("DELETE FROM review WHERE review_id = 'u-r1'")
    val counts = writer().write(Iterator(row("ux-1", "reviews")))
    assertEquals(counts.refreshed, 1L)
    assertEquals(source("ux-1").map(texts), Some(Nil))
    assertEquals(search("weekday"), Nil)
  }

  test("a reviews update for a business that is not indexed, or a delete of a missing one, is not an error") {
    addReview("m-1", "mx-1", "u-1", "Review of a business the index has not seen", "2026-11-01 10:00:00")
    val counts = writer().write(Iterator(row("mx-1", "reviews"), row("mx-2", "delete")))
    assertEquals(counts, OpenSearchBulkWriter.Counts(indexed = 0, deleted = 1, refreshed = 1))
    assertEquals(source("mx-1"), None)
  }
}
