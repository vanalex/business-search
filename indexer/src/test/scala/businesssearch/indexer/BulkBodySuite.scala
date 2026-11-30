package businesssearch.indexer

import businesssearch.indexer.OpenSearchBulkWriter.{Action, Counts}
import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}

import scala.jdk.CollectionConverters._

class BulkBodySuite extends munit.FunSuite {
  private val json = new ObjectMapper()

  private def lines(body: String): List[JsonNode] = body.split('\n').toList.map(json.readTree)

  private def texts(node: JsonNode): List[String] = node.path("review_text").elements().asScala.map(_.asText()).toList

  private val doc = """{"business_id":"b-1","name":"Trattoria"}"""

  test("index adds the business's review text, newest first, to the event's document") {
    val body = OpenSearchBulkWriter.ndjson("businesses", Seq(Action("b-1", "index", Some(doc))), Map("b-1" -> Seq("New", "Old")))
    val List(meta, source) = lines(body)
    assertEquals(meta.path("index").path("_id").asText(), "b-1")
    assertEquals(meta.path("index").path("_index").asText(), "businesses")
    assertEquals(source.path("name").asText(), "Trattoria")
    assertEquals(texts(source), List("New", "Old"))
    assert(body.endsWith("\n"), "the _bulk body must end with a newline")
  }

  test("index without review text leaves review_text out") {
    val List(_, source) = lines(OpenSearchBulkWriter.ndjson("businesses", Seq(Action("b-1", "index", Some(doc))), Map.empty))
    assert(!source.has("review_text"))
  }

  test("reviews is a partial update of review_text only, an empty array once no review has text") {
    val body = OpenSearchBulkWriter.ndjson(
      "businesses",
      Seq(Action("b-1", "reviews", None), Action("b-2", "reviews", None)),
      Map("b-1" -> Seq("Quiet room"))
    )
    val List(meta1, update1, meta2, update2) = lines(body)
    assertEquals(meta1.path("update").path("_id").asText(), "b-1")
    assertEquals(update1.fieldNames().asScala.toList, List("doc"))
    assertEquals(update1.path("doc").fieldNames().asScala.toList, List("review_text"))
    assertEquals(texts(update1.path("doc")), List("Quiet room"))
    assertEquals(meta2.path("update").path("_id").asText(), "b-2")
    assertEquals(texts(update2.path("doc")), Nil)
    assert(update2.path("doc").path("review_text").isArray)
  }

  test("delete is a single line, and the counts add up per action") {
    val actions = Seq(Action("b-1", "delete", None), Action("b-2", "index", Some(doc)), Action("b-3", "reviews", None))
    val body    = OpenSearchBulkWriter.ndjson("businesses", actions, Map.empty)
    assertEquals(lines(body).map(_.fieldNames().next()), List("delete", "index", "business_id", "update", "doc"))
    assertEquals(Counts.of(actions), Counts(indexed = 1, deleted = 1, refreshed = 1))
  }
}
