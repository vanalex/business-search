package businesssearch.search

import businesssearch.config.OpenSearchConfig
import businesssearch.domain.*
import cats.effect.{IO, Ref}
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.implicits.*

import scala.concurrent.duration.*

/** The HTTP side of [[OpenSearchRepository]], against a fake OpenSearch. */
class OpenSearchRepositorySuite extends CatsEffectSuite:

  private val config = OpenSearchConfig("http://os:9200", "businesses", queryTimeout = 100.millis, requestTimeout = 300.millis)

  private val emptyHits = Json.obj(
    "timed_out" -> Json.False,
    "hits"      -> Json.obj("total" -> Json.obj("value" -> Json.fromInt(0), "relation" -> Json.fromString("eq")), "hits" -> Json.arr())
  )

  private def repo(app: HttpApp[IO]) = OpenSearchRepository(Client.fromHttpApp(app), uri"http://os:9200", config)

  private def failureOf(app: HttpApp[IO]): IO[Throwable] =
    repo(app).search(SearchQuery.default).attempt.map(_.swap.getOrElse(fail("expected a failure")))

  test("POSTs the query to /{index}/_search, ignoring a missing index") {
    for
      seen   <- Ref.of[IO, Option[(Method, Uri, Json)]](None)
      app     = HttpApp[IO](req => req.as[Json].flatMap(body => seen.set(Some((req.method, req.uri, body)))) *> Ok(emptyHits))
      result <- repo(app).search(SearchQuery.default.copy(text = Some("pasta")))
      req    <- seen.get
    yield
      assertEquals(result, SearchResult(0, totalIsExact = true, Nil))
      val (method, uri, body) = req.get
      assertEquals(method, Method.POST)
      assertEquals(uri.renderString, "http://os:9200/businesses/_search?ignore_unavailable=true")
      assertEquals(body, OpenSearchQuery.body(SearchQuery.default.copy(text = Some("pasta")), config.queryTimeout))
  }

  test("5xx and 429 are Unavailable") {
    for
      e503 <- failureOf(HttpApp[IO](_ => ServiceUnavailable("down")))
      e429 <- failureOf(HttpApp[IO](_ => TooManyRequests("slow down")))
    yield
      assert(e503.isInstanceOf[SearchFailure.Unavailable], e503)
      assert(e429.isInstanceOf[SearchFailure.Unavailable], e429)
  }

  test("a connection error is Unavailable") {
    failureOf(HttpApp[IO](_ => IO.raiseError(java.net.ConnectException("Connection refused")))).map { e =>
      assert(e.isInstanceOf[SearchFailure.Unavailable], e)
    }
  }

  test("a slow answer is a Timeout") {
    failureOf(HttpApp[IO](_ => IO.sleep(5.seconds) *> Ok(emptyHits))).map { e =>
      assert(e.isInstanceOf[SearchFailure.Timeout], e)
    }
  }

  test("a 4xx is a plain error (our bug), not a backend failure") {
    failureOf(HttpApp[IO](_ => BadRequest("parsing_exception"))).map { e =>
      assert(!e.isInstanceOf[SearchFailure], e)
      assert(e.getMessage.contains("400"), e.getMessage)
    }
  }
