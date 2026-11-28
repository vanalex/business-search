package businesssearch.http

import businesssearch.domain.{Business, UpsertOutcome}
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
    "stars"        -> b.stars.asJson,
    "review_count" -> b.reviewCount.asJson,
    "updated_at"   -> b.updatedAt.toString.asJson
  )

  def fieldError(e: FieldError): Json =
    Json.obj("field" -> e.field.asJson, "message" -> e.message.asJson)

  def outcome(o: UpsertOutcome): String = o match
    case UpsertOutcome.Created   => "created"
    case UpsertOutcome.Updated   => "updated"
    case UpsertOutcome.Unchanged => "unchanged"
