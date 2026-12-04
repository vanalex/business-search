package businesssearch.http

import businesssearch.domain.*
import businesssearch.search.SearchRepository
import cats.effect.{IO, Ref}
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.*
import org.http4s.implicits.*

import java.time.Instant

class SearchRoutesSuite extends CatsEffectSuite:

  private val business = Business(
    businessId = "b-0001",
    name = "Trattoria Demo",
    address = Some("1 Example St"),
    city = Some("San Francisco"),
    state = Some("CA"),
    postalCode = None,
    location = Location(37.788, -122.4075),
    categories = List("Restaurants", "Italian"),
    isOpen = true,
    source = None,
    stars = Some(BigDecimal("4.5")),
    reviewCount = 2,
    updatedAt = Instant.parse("2026-11-28T12:00:00Z")
  )

  /** Records the query it was given and answers with `answer`. */
  private final class StubRepo(answer: IO[SearchResult], seen: Ref[IO, Option[SearchQuery]]) extends SearchRepository:
    def search(query: SearchQuery): IO[SearchResult] = seen.set(Some(query)) *> answer

  private def run(uri: Uri, answer: IO[SearchResult] = IO.pure(SearchResult(0, true, Nil))): IO[(Response[IO], Json, Option[SearchQuery])] =
    for
      seen <- Ref.of[IO, Option[SearchQuery]](None)
      resp <- SearchRoutes(StubRepo(answer, seen)).routes.orNotFound.run(Request[IO](Method.GET, uri))
      json <- resp.as[Json]
      q    <- seen.get
    yield (resp, json, q)

  private def mediaType(resp: Response[IO]) = resp.contentType.map(ct => s"${ct.mediaType.mainType}/${ct.mediaType.subType}")

  test("returns results with paging info, distance and score") {
    val result = SearchResult(41, totalIsExact = true, List(SearchHit(business, Some(123.4), 3.21)))
    run(uri"/v1/search?q=pizza&lat=37.788&lon=-122.4075&page=2&size=5", IO.pure(result)).map { (resp, json, q) =>
      assertEquals(resp.status, Status.Ok)
      assertEquals(q.flatMap(_.text), Some("pizza"))
      val c = json.hcursor
      assertEquals(c.get[Long]("total"), Right(41L))
      assertEquals(c.get[Boolean]("total_is_exact"), Right(true))
      assertEquals(c.get[Int]("page"), Right(2))
      assertEquals(c.get[Int]("size"), Right(5))
      val hit = c.downField("results").downN(0)
      assertEquals(hit.get[String]("business_id"), Right("b-0001"))
      assertEquals(hit.get[Long]("distance_m"), Right(123L))
      assertEquals(hit.get[Double]("score"), Right(3.21))
      assertEquals(hit.get[Double]("stars"), Right(4.5))
      assert(hit.downField("postal_code").focus.exists(_.isNull), "null fields are kept, as in the PUT response")
    }
  }

  test("no distance_m without a location") {
    run(uri"/v1/search", IO.pure(SearchResult(1, true, List(SearchHit(business, None, 1.0))))).map { (_, json, _) =>
      assert(json.hcursor.downField("results").downN(0).downField("distance_m").failed)
    }
  }

  test("invalid parameters: 400 problem+json listing each one, and no search") {
    run(uri"/v1/search?lat=95&open=maybe&sort=name").map { (resp, json, q) =>
      assertEquals(resp.status, Status.BadRequest)
      assertEquals(mediaType(resp), Some("application/problem+json"))
      assertEquals(json.hcursor.get[String]("type"), Right("https://business-search/errors/validation"))
      val fields = json.hcursor.downField("errors").as[List[Json]].toOption.get.flatMap(_.hcursor.get[String]("field").toOption)
      assertEquals(fields.toSet, Set("lat", "open", "sort"))
      assertEquals(q, None)
    }
  }

  test("backend timeout: 504 problem+json") {
    run(uri"/v1/search?q=x", IO.raiseError(SearchFailure.Timeout("slow"))).map { (resp, json, _) =>
      assertEquals(resp.status, Status.GatewayTimeout)
      assertEquals(mediaType(resp), Some("application/problem+json"))
      assertEquals(json.hcursor.get[String]("type"), Right("https://business-search/errors/search-timeout"))
    }
  }

  test("backend unavailable: 503 problem+json without internal details") {
    run(uri"/v1/search?q=x", IO.raiseError(SearchFailure.Unavailable("connect to 10.0.0.7:9200 refused"))).map { (resp, json, _) =>
      assertEquals(resp.status, Status.ServiceUnavailable)
      assertEquals(json.hcursor.get[String]("type"), Right("https://business-search/errors/search-unavailable"))
      assert(!json.noSpaces.contains("10.0.0.7"))
    }
  }
