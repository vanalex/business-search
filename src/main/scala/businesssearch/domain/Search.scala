package businesssearch.domain

/** Only businesses within `radiusMeters` of `origin`; also used for the distance decay. */
final case class GeoFilter(origin: Location, radiusMeters: Double)

/** Result order. `Relevance` combines text match, rating and (with a location) distance;
  * `Distance` is nearest first and needs a location.
  */
enum SearchSort:
  case Relevance, Distance

/** A validated search request. `page` is 1-based. */
final case class SearchQuery(
    text: Option[String],
    geo: Option[GeoFilter],
    categories: List[String],
    open: Option[Boolean],
    page: Int,
    size: Int,
    sort: SearchSort = SearchSort.Relevance
):
  def from: Int = (page - 1) * size

object SearchQuery:
  val default: SearchQuery = SearchQuery(None, None, Nil, None, page = 1, size = 10)

/** One result. `distanceMeters` is set when the query had a location. */
final case class SearchHit(business: Business, distanceMeters: Option[Double], score: Double)

/** @param totalIsExact false when OpenSearch stopped counting (more than 10,000 matches). */
final case class SearchResult(total: Long, totalIsExact: Boolean, hits: List[SearchHit])

/** Failures of the search backend that the API reports as their own status codes. */
sealed abstract class SearchFailure(message: String, cause: Throwable = null) extends Exception(message, cause)

object SearchFailure:
  /** The backend did not answer in time, or answered with partial (timed-out) results. */
  final class Timeout(message: String) extends SearchFailure(message)

  /** The backend could not be reached, or answered with a 5xx / 429. */
  final class Unavailable(message: String, cause: Throwable = null) extends SearchFailure(message, cause)
