package businesssearch.domain

import java.time.Instant

/** A validated review as written by a user. The business and user come from the URL and the caller. */
final case class ReviewInput(stars: Int, text: Option[String])

/** A review as stored in MySQL. There is at most one per (business, user). */
final case class Review(
    reviewId: String,
    businessId: String,
    userId: String,
    stars: Int,
    text: Option[String],
    createdAt: Instant,
    updatedAt: Instant
)

/** One page of a business's reviews, plus how many it has in total. */
final case class ReviewPage(total: Long, reviews: List[Review])

enum DeleteOutcome:
  case Deleted, ReviewNotFound, BusinessNotFound
