package businesssearch.search

import businesssearch.domain.*
import io.circe.{Decoder, DecodingFailure, HCursor, Json}
import io.circe.syntax.*

import java.time.Instant
import scala.concurrent.duration.FiniteDuration

/** Builds the OpenSearch `_search` body for a [[SearchQuery]] and reads the response back.
  *
  * Ranking: `function_score` multiplies the text score (or a constant 1 with no `q`) by
  *  - a rating factor `log10(2 + stars)` (missing stars count as [[MissingStars]], so unrated
  *    businesses are not buried), and
  *  - with a location, a gaussian distance decay centred on it: 1 at the origin, 0.5 at
  *    radius / 2, about 0.06 at the radius.
  * Filters (radius, category, open) do not affect the score. Ties are broken by business id
  * so paging is stable.
  *
  * With [[SearchSort.Distance]] the same query runs, but hits are sorted by arc distance from
  * the search point (nearest first); `track_scores` keeps `_score` filled in for the response.
  */
object OpenSearchQuery:
  val TextFields: List[String] = List("name^3", "categories^2", "address", "review_text")
  val FuzzyFields: List[String] = List("name^3", "categories^2")
  val FuzzyBoost: Double        = 0.5
  val MissingStars: Double     = 3.0

  /** Everything except review_text, which can be large and is not part of the response. */
  private val SourceFields = List(
    "business_id", "name", "address", "city", "state", "postal_code", "location",
    "categories", "is_open", "stars", "review_count", "updated_at"
  )

  def body(q: SearchQuery, timeout: FiniteDuration): Json =
    val textQuery = q.text match
      case Some(text) => Json.obj("bool" -> Json.obj("should" -> Json.arr(exact(text), fuzzy(text)), "minimum_should_match" -> 1.asJson))
      case None       => Json.obj("match_all" -> Json.obj())

    val filters = List(
      q.geo.map(g => Json.obj("geo_distance" -> Json.obj("distance" -> meters(g.radiusMeters), "location" -> latLon(g.origin)))),
      Option.when(q.categories.nonEmpty)(Json.obj("terms" -> Json.obj("categories.raw" -> q.categories.asJson))),
      q.open.map(open => Json.obj("term" -> Json.obj("is_open" -> open.asJson)))
    ).flatten

    val functions = List(
      Some(Json.obj("field_value_factor" -> Json.obj("field" -> "stars".asJson, "modifier" -> "log2p".asJson, "missing" -> MissingStars.asJson))),
      q.geo.map { g =>
        Json.obj(
          "gauss" -> Json.obj(
            "location" -> Json.obj("origin" -> latLon(g.origin), "scale" -> meters(g.radiusMeters / 2), "decay" -> 0.5.asJson)
          )
        )
      }
    ).flatten

    Json.obj(
      "from"             -> q.from.asJson,
      "size"             -> q.size.asJson,
      "timeout"          -> s"${timeout.toMillis}ms".asJson,
      "track_total_hits" -> 10000.asJson,
      "_source"          -> SourceFields.asJson,
      "sort"             -> sort(q),
      "track_scores"     -> (q.sort == SearchSort.Distance).asJson,
      "query" -> Json.obj(
        "function_score" -> Json.obj(
          "query"      -> Json.obj("bool" -> Json.obj("must" -> textQuery, "filter" -> filters.asJson)),
          "functions"  -> functions.asJson,
          "score_mode" -> "multiply".asJson,
          "boost_mode" -> "multiply".asJson
        )
      )
    )

  /** Reads a `_search` response. A timed-out (partial) response is a [[SearchFailure.Timeout]]. */
  def parse(q: SearchQuery, json: Json): Either[Throwable, SearchResult] =
    val c = json.hcursor
    if c.get[Boolean]("timed_out").getOrElse(false) then
      Left(SearchFailure.Timeout("OpenSearch reported timed_out: the query took longer than its time limit"))
    else
      for
        total    <- c.downField("hits").downField("total").get[Long]("value")
        relation <- c.downField("hits").downField("total").get[String]("relation")
        hits     <- c.downField("hits").get[List[Json]]("hits")
        parsed   <- hits.traverseEither(hit(q, _))
      yield SearchResult(total, totalIsExact = relation == "eq", parsed)

  private def hit(q: SearchQuery, json: Json): Either[DecodingFailure, SearchHit] =
    val c = json.hcursor
    for
      score    <- c.get[Option[Double]]("_score")
      business <- c.downField("_source").as[Business](using businessDecoder)
    yield SearchHit(business, q.geo.map(g => Geo.distanceMeters(g.origin, business.location)), score.getOrElse(0.0))

  /** The indexed document, as written by the indexer (see BusinessEvents.document). */
  private val businessDecoder: Decoder[Business] = (c: HCursor) =>
    for
      id          <- c.get[String]("business_id")
      name        <- c.get[String]("name")
      address     <- c.get[Option[String]]("address")
      city        <- c.get[Option[String]]("city")
      state       <- c.get[Option[String]]("state")
      postal      <- c.get[Option[String]]("postal_code")
      lat         <- c.downField("location").get[Double]("lat")
      lon         <- c.downField("location").get[Double]("lon")
      categories  <- c.get[Option[List[String]]]("categories")
      isOpen      <- c.get[Option[Boolean]]("is_open")
      stars       <- c.get[Option[BigDecimal]]("stars")
      reviewCount <- c.get[Option[Int]]("review_count")
      updatedAt   <- c.get[Instant]("updated_at")
    yield Business(id, name, address, city, state, postal, Location(lat, lon), categories.getOrElse(Nil),
      isOpen.getOrElse(true), None, stars, reviewCount.getOrElse(0), updatedAt)

  private def exact(text: String): Json =
    Json.obj("multi_match" -> Json.obj("query" -> text.asJson, "fields" -> TextFields.asJson))

  /** Tolerates typos (1 edit for words of 3–5 letters, 2 from 6) in names and categories only:
    * review text is long enough that fuzzy matches there are mostly noise. The first letter must
    * be right, and a fuzzy match counts half, so correct spellings rank above near misses
    * ("pizza" also fuzzy-matches "Piazza").
    */
  private def fuzzy(text: String): Json =
    Json.obj(
      "multi_match" -> Json.obj(
        "query"         -> text.asJson,
        "fields"        -> FuzzyFields.asJson,
        "fuzziness"     -> "AUTO".asJson,
        "prefix_length" -> 1.asJson,
        "boost"         -> FuzzyBoost.asJson
      )
    )

  private def sort(q: SearchQuery): Json =
    val tieBreak = Json.obj("business_id" -> "asc".asJson)
    (q.sort, q.geo) match
      case (SearchSort.Distance, Some(g)) =>
        val byDistance = Json.obj(
          "_geo_distance" -> Json.obj(
            "location"      -> latLon(g.origin),
            "order"         -> "asc".asJson,
            "unit"          -> "m".asJson,
            "distance_type" -> "arc".asJson
          )
        )
        Json.arr(byDistance, tieBreak)
      // Validation rejects sort=distance without a location; fall back to relevance regardless.
      case _ => Json.arr("_score".asJson, tieBreak)

  private def latLon(l: Location): Json = Json.obj("lat" -> l.lat.asJson, "lon" -> l.lon.asJson)

  private def meters(m: Double): Json =
    s"${BigDecimal(m).setScale(1, BigDecimal.RoundingMode.HALF_UP).bigDecimal.stripTrailingZeros.toPlainString}m".asJson

  extension [A](xs: List[A])
    private def traverseEither[E, B](f: A => Either[E, B]): Either[E, List[B]] =
      xs.foldRight(Right(Nil): Either[E, List[B]])((a, acc) => f(a).flatMap(b => acc.map(b :: _)))

object Geo:
  private val EarthRadiusMeters = 6371008.7714 // the mean radius OpenSearch uses for arc distances

  /** Great-circle (haversine) distance. */
  def distanceMeters(a: Location, b: Location): Double =
    val dLat = math.toRadians(b.lat - a.lat)
    val dLon = math.toRadians(b.lon - a.lon)
    val h = math.pow(math.sin(dLat / 2), 2) +
      math.cos(math.toRadians(a.lat)) * math.cos(math.toRadians(b.lat)) * math.pow(math.sin(dLon / 2), 2)
    2 * EarthRadiusMeters * math.asin(math.min(1.0, math.sqrt(h)))
