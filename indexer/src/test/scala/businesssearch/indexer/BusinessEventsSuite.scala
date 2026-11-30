package businesssearch.indexer

import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import org.apache.spark.sql.SparkSession

import scala.jdk.CollectionConverters._

class BusinessEventsSuite extends munit.FunSuite {

  private lazy val spark = SparkSession
    .builder()
    .master("local[1]")
    .appName("business-events-test")
    .config("spark.sql.shuffle.partitions", "1")
    .config("spark.ui.enabled", "false")
    .getOrCreate()

  override def afterAll(): Unit = spark.stop()

  private val json = new ObjectMapper()

  private def row(id: String, name: String, extra: String = ""): String =
    s"""{"business_id":"$id","name":"$name","address":null,"city":"San Francisco","state":"CA",
       |"postal_code":"94108","latitude":37.788,"longitude":-122.4075,"stars":"4.5","review_count":2,
       |"is_open":1,"categories":"Restaurants, Italian ,, ","updated_at":"2026-11-28T15:19:28.243Z"$extra}""".stripMargin

  private def event(op: String, before: String, after: String): String =
    s"""{"before":$before,"after":$after,"op":"$op","ts_ms":1}"""

  private val BusinessTopic = "yelp.yelp.business"
  private val ReviewTopic   = "yelp.yelp.review"

  private def review(id: String, businessId: String, text: String): String =
    s"""{"review_id":"$id","business_id":"$businessId","user_id":"u-1","stars":4,"text":"$text",
       |"recommended":1,"created_at":1764000000000,"updated_at":"2026-11-30T10:00:00.000Z"}""".stripMargin

  /** Runs latestActions over (offset, value) rows of the business topic. */
  private def actions(messages: (Long, String)*): Map[String, (String, Option[JsonNode])] =
    actionsFrom(messages.map { case (offset, value) => (BusinessTopic, offset, value) }: _*)

  /** Runs latestActions over (topic, offset, value) rows and returns business_id -> (action, document). */
  private def actionsFrom(messages: (String, Long, String)*): Map[String, (String, Option[JsonNode])] = {
    import spark.implicits._
    val kafka = messages.toSeq.toDF("topic", "offset", "value")
    BusinessEvents
      .latestActions(kafka, ReviewTopic)
      .collect()
      .map { r =>
        r.getString(0) -> (r.getString(1), Option(r.getString(2)).map(json.readTree))
      }
      .toMap
  }

  test("a snapshot row becomes an index action with the OpenSearch document shape") {
    val result = actions(0L -> event("r", "null", row("b-1", "Trattoria")))
    val (action, doc) = result("b-1")
    assertEquals(action, "index")
    val d = doc.get
    assertEquals(d.path("name").asText(), "Trattoria")
    assertEquals(d.path("location").path("lat").asDouble(), 37.788)
    assertEquals(d.path("location").path("lon").asDouble(), -122.4075)
    assertEquals(d.path("categories").elements().asScala.map(_.asText()).toList, List("Restaurants", "Italian"))
    assertEquals(d.path("stars").asDouble(), 4.5)
    assertEquals(d.path("is_open").asBoolean(), true)
    assertEquals(d.path("updated_at").asText(), "2026-11-28T15:19:28.243Z")
    // Null columns are omitted, and nothing outside the strict index mapping is sent.
    assert(!d.has("address"))
    assertEquals(
      d.fieldNames().asScala.toSet,
      Set("business_id", "name", "city", "state", "postal_code", "location", "categories", "stars", "review_count", "is_open", "updated_at")
    )
  }

  test("only the latest event per business is kept") {
    val result = actions(
      0L -> event("c", "null", row("b-1", "First")),
      1L -> event("u", row("b-1", "First"), row("b-1", "Second")),
      2L -> event("c", "null", row("b-2", "Other"))
    )
    assertEquals(result.keySet, Set("b-1", "b-2"))
    assertEquals(result("b-1")._2.get.path("name").asText(), "Second")
  }

  test("a delete wins over earlier events and its tombstone is ignored") {
    val result = actions(
      0L -> event("c", "null", row("b-1", "Short lived")),
      1L -> event("d", row("b-1", "Short lived"), "null"),
      2L -> null // tombstone
    )
    assertEquals(result, Map("b-1" -> ("delete", None)))
  }

  test("closed businesses and missing categories or stars") {
    val closed = row("b-1", "Closed").replace("\"is_open\":1", "\"is_open\":0")
      .replace("\"stars\":\"4.5\"", "\"stars\":null")
      .replace("\"categories\":\"Restaurants, Italian ,, \"", "\"categories\":null")
    val d = actions(0L -> event("u", "null", closed))("b-1")._2.get
    assertEquals(d.path("is_open").asBoolean(), false)
    assert(!d.has("stars"))
    assert(!d.has("categories"))
  }

  // -------------------------------------------------------------- reviews --

  test("a review event becomes a reviews action for its business, with no document") {
    val result = actionsFrom(
      (ReviewTopic, 0L, event("c", "null", review("r-1", "b-1", "Great carbonara"))),
      (ReviewTopic, 1L, event("u", review("r-2", "b-2", "Old"), review("r-2", "b-2", "New"))),
      (ReviewTopic, 2L, event("d", review("r-3", "b-3", "Gone"), "null"))
    )
    assertEquals(result, Map("b-1" -> ("reviews", None), "b-2" -> ("reviews", None), "b-3" -> ("reviews", None)))
  }

  test("a business event in the same batch wins over review events, whatever their offsets") {
    val result = actionsFrom(
      (BusinessTopic, 5L, event("u", "null", row("b-1", "Indexed"))),
      (ReviewTopic, 900L, event("c", "null", review("r-1", "b-1", "Later offset, other topic"))),
      (BusinessTopic, 6L, event("d", row("b-2", "Deleted"), "null")),
      (ReviewTopic, 901L, event("c", "null", review("r-2", "b-2", "Review of a deleted business")))
    )
    assertEquals(result("b-1")._1, "index")
    assertEquals(result("b-1")._2.map(_.path("name").asText()), Some("Indexed"))
    assertEquals(result("b-2"), ("delete", None))
  }

  test("review event offsets are not compared with business offsets") {
    // A low review offset must not hide a business event with a higher offset, or vice versa.
    val result = actionsFrom(
      (ReviewTopic, 0L, event("c", "null", review("r-1", "b-1", "x"))),
      (BusinessTopic, 100L, event("c", "null", row("b-1", "Business")))
    )
    assertEquals(result("b-1")._1, "index")
  }
}
