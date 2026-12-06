package businesssearch.importer

import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory

import java.io.IOException
import java.net.{ConnectException, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import scala.jdk.CollectionConverters._

/** Sends items to `POST /v1/businesses/batch` and adds up the per-item statuses it answers with. */
final class BatchClient(apiUrl: String, http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
  import BatchClient._

  private val log    = LoggerFactory.getLogger(getClass)
  private val mapper = new ObjectMapper()
  private val uri    = URI.create(s"$apiUrl/v1/businesses/batch")

  /** Fails fast, with a message that says what to do, when the API cannot take writes: run this before
    * spending a minute reading Overture. Looks up a business that does not exist, so a 404 shows that the
    * API answers and can reach MySQL; a 5xx usually means MySQL is down.
    */
  def checkReachable(): Unit = {
    val probe   = URI.create(s"$apiUrl/v1/businesses/importer-reachability-check")
    val request = HttpRequest.newBuilder(probe).timeout(Duration.ofSeconds(10)).GET().build()
    val status  = call(request).statusCode()
    if (status != 200 && status != 404)
      throw new ApiUnavailable(s"API at $apiUrl answered $status to GET $probe (expected 404). Check the API's log; is MySQL up (docker compose ps)?")
  }

  /** @param items JSON objects, as produced by [[OverturePlaces.toItems]]; at most 500. */
  def send(items: Seq[String]): Counts = {
    val body = items.mkString("{\"items\":[", ",", "]}")
    val request = HttpRequest
      .newBuilder(uri)
      .timeout(Duration.ofSeconds(60))
      .header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(body))
      .build()
    val response = call(request)
    if (response.statusCode() != 200)
      throw new IllegalStateException(s"batch API answered ${response.statusCode()}: ${response.body().take(500)}")

    mapper.readTree(response.body()).path("results").elements().asScala.foldLeft(Counts.Zero) { (c, r) =>
      r.path("status").asText() match {
        case "created"   => c.copy(created = c.created + 1)
        case "updated"   => c.copy(updated = c.updated + 1)
        case "unchanged" => c.copy(unchanged = c.unchanged + 1)
        case _ =>
          log.warn(s"rejected ${r.path("business_id").asText()}: ${r.path("errors")}")
          c.copy(rejected = c.rejected + 1)
      }
    }
  }

  private def call(request: HttpRequest): HttpResponse[String] =
    try http.send(request, HttpResponse.BodyHandlers.ofString())
    catch {
      case e: ConnectException =>
        throw new ApiUnavailable(s"API not reachable at $apiUrl: is it running (sbt run)? Set API_URL if it listens elsewhere.", e)
      case e: java.net.http.HttpTimeoutException =>
        throw new ApiUnavailable(s"API at $apiUrl did not answer ${request.method()} ${request.uri()} within ${request.timeout().orElse(null)}", e)
      case e: IOException =>
        throw new ApiUnavailable(s"calling the API at $apiUrl failed: $e", e)
    }
}

object BatchClient {
  /** The API cannot be reached or cannot take writes. The message says what to check. */
  final class ApiUnavailable(message: String, cause: Throwable = null) extends RuntimeException(message, cause)

  final case class Counts(created: Int, updated: Int, unchanged: Int, rejected: Int) {
    def +(o: Counts): Counts = Counts(created + o.created, updated + o.updated, unchanged + o.unchanged, rejected + o.rejected)
    def total: Int           = created + updated + unchanged + rejected
    override def toString    = s"created $created, updated $updated, unchanged $unchanged, rejected $rejected"
  }
  object Counts { val Zero: Counts = Counts(0, 0, 0, 0) }
}
