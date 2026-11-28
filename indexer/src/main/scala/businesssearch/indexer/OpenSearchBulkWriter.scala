package businesssearch.indexer

import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.spark.sql.Row

import java.io.IOException
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import scala.jdk.CollectionConverters._

/** Sends `latestActions` rows to OpenSearch with the `_bulk` API.
  *
  * The document id is the business id, so replaying events (after a restart from a checkpoint)
  * overwrites the same documents: the sink is idempotent. Any item that fails, other than deleting
  * a document that is already gone, fails the micro-batch, and Spark retries it from the checkpoint.
  *
  * Serializable and holds only settings; the HTTP client is created on the executor.
  */
final class OpenSearchBulkWriter(baseUrl: String, index: String, bulkSize: Int) extends Serializable {
  import OpenSearchBulkWriter._

  /** Writes one partition and returns (indexed, deleted). */
  def write(rows: Iterator[Row]): (Long, Long) = {
    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    rows.grouped(bulkSize).foldLeft((0L, 0L)) { case ((indexed, deleted), chunk) =>
      val body = new StringBuilder
      chunk.foreach { row =>
        val id     = row.getAs[String]("business_id")
        val action = row.getAs[String]("action")
        body.append(actionLine(action, id)).append('\n')
        if (action == BusinessEvents.Index) body.append(row.getAs[String]("document")).append('\n')
      }
      send(client, body.toString)
      val deletes = chunk.count(_.getAs[String]("action") == BusinessEvents.Delete).toLong
      (indexed + chunk.size - deletes, deleted + deletes)
    }
  }

  private def actionLine(action: String, id: String): String = {
    val meta = Json.createObjectNode()
    meta.putObject(action).put("_index", index).put("_id", id)
    Json.writeValueAsString(meta)
  }

  private def send(client: HttpClient, ndjson: String): Unit = {
    val request = HttpRequest
      .newBuilder(URI.create(s"$baseUrl/_bulk"))
      .timeout(Duration.ofSeconds(60))
      .header("Content-Type", "application/x-ndjson")
      .POST(HttpRequest.BodyPublishers.ofString(ndjson))
      .build()

    val response = withRetries(client.send(request, HttpResponse.BodyHandlers.ofString()))
    if (response.statusCode() / 100 != 2)
      throw new IOException(s"OpenSearch _bulk answered ${response.statusCode()}: ${response.body().take(500)}")
    checkItems(response.body())
  }

  /** Retries connection errors, 429 and 5xx a few times with backoff; then the batch fails. */
  private def withRetries(call: => HttpResponse[String]): HttpResponse[String] = {
    def attempt(n: Int): HttpResponse[String] = {
      val result =
        try Right(call)
        catch { case e: IOException => Left(e) }
      result match {
        case Right(r) if r.statusCode() != 429 && r.statusCode() < 500 => r
        case other if n < MaxAttempts =>
          Thread.sleep(500L * (1L << n))
          attempt(n + 1)
        case Right(r) => r
        case Left(e)  => throw e
      }
    }
    attempt(1)
  }

  private def checkItems(body: String): Unit = {
    val json = Json.readTree(body)
    if (json.path("errors").asBoolean(false)) {
      val failures = json.path("items").elements().asScala.toList.flatMap { item =>
        // Each item is {"<action>": {...result...}}
        val action = item.fieldNames().next()
        val result = item.path(action)
        val status           = result.path("status").asInt()
        val alreadyDeleted   = action == BusinessEvents.Delete && status == 404
        if (status / 100 == 2 || alreadyDeleted) None
        else Some(s"$action ${result.path("_id").asText()}: $status ${result.path("error")}")
      }
      if (failures.nonEmpty)
        throw new IOException(s"${failures.size} bulk item(s) failed, first: ${failures.take(3).mkString("; ")}")
    }
  }
}

object OpenSearchBulkWriter {
  private val MaxAttempts = 4
  private val Json        = new ObjectMapper()
}
