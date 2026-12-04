package businesssearch.domain

import java.time.Instant

final case class Location(lat: Double, lon: Double)

/** Where an imported business came from, e.g. `Source("overture", "<gers id>")`. */
final case class Source(name: String, id: String)

/** A validated business as supplied by a client. `stars` and `review_count` are
  * deliberately absent: they are computed from reviews, never written by clients.
  */
final case class BusinessInput(
    businessId: String,
    name: String,
    address: Option[String],
    city: Option[String],
    state: Option[String],
    postalCode: Option[String],
    location: Location,
    categories: List[String],
    isOpen: Boolean,
    source: Option[Source] = None
)

/** A business as stored in MySQL, including server-managed fields. */
final case class Business(
    businessId: String,
    name: String,
    address: Option[String],
    city: Option[String],
    state: Option[String],
    postalCode: Option[String],
    location: Location,
    categories: List[String],
    isOpen: Boolean,
    source: Option[Source],
    stars: Option[BigDecimal],
    reviewCount: Int,
    updatedAt: Instant
)

enum UpsertOutcome:
  case Created, Updated, Unchanged
