package businesssearch.search

import businesssearch.domain.*
import io.circe.Json
import io.circe.jawn.parse as parseJson

import java.time.Instant
import scala.concurrent.duration.*

class OpenSearchQuerySuite extends munit.FunSuite:

  private val unionSquare = Location(37.788, -122.4075)

  private def at(json: Json, path: String*): Json =
    path.foldLeft(json.hcursor: io.circe.ACursor)((c, p) => p.toIntOption.fold(c.downField(p))(c.downN)).focus.getOrElse(fail(s"no ${path.mkString(".")} in $json"))

  test("no text, no location: match_all with only the rating factor and no filters") {
    val body = OpenSearchQuery.body(SearchQuery.default, 1.second)
    val fs   = at(body, "query", "function_score")
    assertEquals(at(fs, "query", "bool", "must"), Json.obj("match_all" -> Json.obj()))
    assertEquals(at(fs, "query", "bool", "filter"), Json.arr())
    assertEquals(at(fs, "functions").asArray.map(_.size), Some(1))
    assert(at(fs, "functions", "0", "field_value_factor").isObject)
    assertEquals(at(body, "from"), Json.fromInt(0))
    assertEquals(at(body, "size"), Json.fromInt(10))
    assertEquals(at(body, "timeout"), Json.fromString("1000ms"))
  }

  test("every parameter becomes a filter or a function") {
    val q    = SearchQuery(Some("pizza"), Some(GeoFilter(unionSquare, 1000)), List("Italian", "Pizza"), Some(true), page = 3, size = 20)
    val body = OpenSearchQuery.body(q, 750.millis)
    val fs   = at(body, "query", "function_score")

    assertEquals(at(fs, "query", "bool", "must", "multi_match", "query"), Json.fromString("pizza"))
    val filters = at(fs, "query", "bool", "filter").asArray.get
    assertEquals(filters.flatMap(_.asObject.flatMap(_.keys.headOption)).toList, List("geo_distance", "terms", "term"))
    assertEquals(at(filters(0), "geo_distance", "distance"), Json.fromString("1000m"))
    assertEquals(at(filters(1), "terms", "categories.raw"), Json.arr(Json.fromString("Italian"), Json.fromString("Pizza")))
    assertEquals(at(filters(2), "term", "is_open"), Json.True)

    assertEquals(at(fs, "functions", "1", "gauss", "location", "scale"), Json.fromString("500m"))
    assertEquals(at(fs, "score_mode"), Json.fromString("multiply"))
    assertEquals(at(body, "from"), Json.fromInt(40))
    assertEquals(at(body, "timeout"), Json.fromString("750ms"))
  }

  private val response = parseJson("""
    {
      "timed_out": false,
      "hits": {
        "total": {"value": 2, "relation": "eq"},
        "hits": [
          {"_id": "b-1", "_score": 2.5, "_source": {
            "business_id": "b-1", "name": "Trattoria", "address": "1 Example St", "city": "San Francisco",
            "state": "CA", "postal_code": "94108", "location": {"lat": 37.789, "lon": -122.4075},
            "categories": ["Restaurants", "Italian"], "is_open": true, "stars": 4.5, "review_count": 2,
            "updated_at": "2026-11-28T19:57:03.569Z"}},
          {"_id": "b-2", "_score": 1.0, "_source": {
            "business_id": "b-2", "name": "Bare", "location": {"lat": 37.788, "lon": -122.4075},
            "categories": [], "is_open": false, "review_count": 0, "updated_at": "2026-11-28T19:57:03Z"}}
        ]
      }
    }""").toOption.get

  test("parses hits into businesses, with distances when the query had a location") {
    val q      = SearchQuery.default.copy(geo = Some(GeoFilter(unionSquare, 5000)))
    val result = OpenSearchQuery.parse(q, response).fold(throw _, identity)
    assertEquals(result.total, 2L)
    assert(result.totalIsExact)
    val List(first, second) = result.hits: @unchecked
    assertEquals(first.business.businessId, "b-1")
    assertEquals(first.business.stars, Some(BigDecimal("4.5")))
    assertEquals(first.business.updatedAt, Instant.parse("2026-11-28T19:57:03.569Z"))
    assertEquals(first.score, 2.5)
    assertEqualsDouble(first.distanceMeters.get, 111.2, 0.5) // 0.001° of latitude
    assertEquals(second.business.address, None)
    assertEquals(second.business.stars, None)
    assertEqualsDouble(second.distanceMeters.get, 0.0, 0.001)
  }

  test("no distance without a location; gte totals are not exact") {
    val gte    = response.hcursor.downField("hits").downField("total").downField("relation").withFocus(_ => Json.fromString("gte")).top.get
    val result = OpenSearchQuery.parse(SearchQuery.default, gte).fold(throw _, identity)
    assert(!result.totalIsExact)
    assert(result.hits.forall(_.distanceMeters.isEmpty))
  }

  test("a timed-out response is a Timeout failure") {
    val timedOut = response.mapObject(_.add("timed_out", Json.True))
    assert(OpenSearchQuery.parse(SearchQuery.default, timedOut).left.exists(_.isInstanceOf[SearchFailure.Timeout]))
  }

  test("haversine distance") {
    // One degree along a meridian is 2πR / 360; one degree of longitude at 60° is half that.
    assertEqualsDouble(Geo.distanceMeters(Location(10, 20), Location(11, 20)), 111195.1, 0.5)
    assertEqualsDouble(Geo.distanceMeters(Location(60, 20), Location(60, 21)), 55597.0, 50.0)
  }
