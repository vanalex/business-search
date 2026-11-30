package businesssearch.indexer

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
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
  * or updating a document that is not there, fails the micro-batch, and Spark retries it from the checkpoint.
  *
  * `review_text` is read from MySQL (see [[ReviewTexts]]) for every business that is indexed or whose
  * reviews changed, one query per bulk request.
  *
  * Serializable and holds only settings; the HTTP client is created on the executor.
  */
final class OpenSearchBulkWriter(baseUrl: String, index: String, bulkSize: Int, reviewTexts: ReviewTexts) extends Serializable {
  import OpenSearchBulkWriter._

  /** Writes one partition and returns how many businesses were indexed, deleted and had their reviews refreshed. */
  def write(rows: Iterator[Row]): Counts = {
    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    rows.map(Action.fromRow).grouped(bulkSize).foldLeft(Counts.Zero) { (counts, chunk) =>
      val texts = reviewTexts.load(chunk.filter(_.action != BusinessEvents.Delete).map(_.businessId))
      send(client, ndjson(index, chunk, texts))
      counts + Counts.of(chunk)
    }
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
        // A delete of a document that is gone, or a review update of a business that is not indexed
        // (yet, or any more): either way the index is already right, or the business event will make it so.
        val missingIsFine    = (action == "delete" || action == "update") && status == 404
        if (status / 100 == 2 || missingIsFine) None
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

  /** One row of `latestActions`. `document` is set for `index` actions only. */
  final case class Action(businessId: String, action: String, document: Option[String])

  object Action {
    def fromRow(row: Row): Action =
      Action(row.getAs[String]("business_id"), row.getAs[String]("action"), Option(row.getAs[String]("document")))
  }

  final case class Counts(indexed: Long, deleted: Long, refreshed: Long) {
    def +(o: Counts): Counts = Counts(indexed + o.indexed, deleted + o.deleted, refreshed + o.refreshed)
  }

  object Counts {
    val Zero: Counts = Counts(0, 0, 0)

    def of(actions: Seq[Action]): Counts = Counts(
      actions.count(_.action == BusinessEvents.Index).toLong,
      actions.count(_.action == BusinessEvents.Delete).toLong,
      actions.count(_.action == BusinessEvents.Reviews).toLong
    )
  }

  /** The `_bulk` body for these actions:
    *  - `index`: the event's document plus `review_text` (left out when the business has no review text),
    *  - `delete`: the document id,
    *  - `reviews`: a partial `update` that sets `review_text` (an empty array once no review has text),
    *    leaving the other fields as the last business event wrote them.
    */
  def ndjson(index: String, actions: Seq[Action], texts: Map[String, Seq[String]]): String = {
    val body = new StringBuilder
    def line(node: ObjectNode): Unit = body.append(Json.writeValueAsString(node)).append('\n')
    def meta(op: String, id: String): ObjectNode = {
      val node = Json.createObjectNode()
      node.putObject(op).put("_index", index).put("_id", id)
      node
    }
    def textArray(node: ObjectNode, id: String): Unit = {
      val array = node.putArray("review_text")
      texts.getOrElse(id, Nil).foreach(array.add)
    }

    actions.foreach { a =>
      a.action match {
        case BusinessEvents.Index =>
          line(meta("index", a.businessId))
          val doc = Json.readTree(a.document.getOrElse(sys.error(s"index action for ${a.businessId} has no document"))).asInstanceOf[ObjectNode]
          if (texts.get(a.businessId).exists(_.nonEmpty)) textArray(doc, a.businessId)
          line(doc)
        case BusinessEvents.Delete =>
          line(meta("delete", a.businessId))
        case BusinessEvents.Reviews =>
          line(meta("update", a.businessId))
          val update = Json.createObjectNode()
          textArray(update.putObject("doc"), a.businessId)
          line(update)
        case other =>
          sys.error(s"unknown action '$other' for ${a.businessId}")
      }
    }
    body.toString
  }
}
