package businesssearch.http

import businesssearch.domain.{Business, Review, ReviewPage, SearchHit, SearchQuery, SearchResult, UpsertOutcome}
import io.circe.Json
import io.circe.syntax.*

/** JSON shapes of the public API (snake_case, matching the MySQL columns). */
object JsonCodecs:
  def business(b: Business): Json = Json.obj(
    "business_id"  -> b.businessId.asJson,
    "name"         -> b.name.asJson,
    "address"      -> b.address.asJson,
    "city"         -> b.city.asJson,
    "state"        -> b.state.asJson,
    "postal_code"  -> b.postalCode.asJson,
    "location"     -> Json.obj("lat" -> b.location.lat.asJson, "lon" -> b.location.lon.asJson),
    "categories"   -> b.categories.asJson,
    "is_open"      -> b.isOpen.asJson,
    "source"       -> b.source.map(_.name).asJson,
    "source_id"    -> b.source.map(_.id).asJson,
    "stars"        -> b.stars.asJson,
    "review_count" -> b.reviewCount.asJson,
    "updated_at"   -> b.updatedAt.toString.asJson
  )

  /** A business plus its search fields: `distance_m` (whole metres, only with a location) and `score`.
    * `source` / `source_id` are left out: they are not in the search index.
    */
  def searchHit(h: SearchHit): Json =
    business(h.business).mapObject { full =>
      val obj          = full.remove("source").remove("source_id")
      val withDistance = h.distanceMeters.fold(obj)(d => obj.add("distance_m", math.round(d).asJson))
      withDistance.add("score", h.score.asJson)
    }

  def searchResult(q: SearchQuery, r: SearchResult): Json = Json.obj(
    "total"          -> r.total.asJson,
    "total_is_exact" -> r.totalIsExact.asJson,
    "page"           -> q.page.asJson,
    "size"           -> q.size.asJson,
    "results"        -> r.hits.map(searchHit).asJson
  )

  def review(r: Review): Json = Json.obj(
    "review_id"   -> r.reviewId.asJson,
    "business_id" -> r.businessId.asJson,
    "user_id"     -> r.userId.asJson,
    "stars"       -> r.stars.asJson,
    "text"        -> r.text.asJson,
    "created_at"  -> r.createdAt.toString.asJson,
    "updated_at"  -> r.updatedAt.toString.asJson
  )

  def reviewPage(page: Int, size: Int, p: ReviewPage): Json = Json.obj(
    "total"   -> p.total.asJson,
    "page"    -> page.asJson,
    "size"    -> size.asJson,
    "results" -> p.reviews.map(review).asJson
  )

  def fieldError(e: FieldError): Json =
    Json.obj("field" -> e.field.asJson, "message" -> e.message.asJson)

  def outcome(o: UpsertOutcome): String = o match
    case UpsertOutcome.Created   => "created"
    case UpsertOutcome.Updated   => "updated"
    case UpsertOutcome.Unchanged => "unchanged"
