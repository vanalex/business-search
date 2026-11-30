package businesssearch

import businesssearch.db.ReviewRepository
import businesssearch.domain.*
import cats.effect.{IO, Ref}
import cats.syntax.all.*

import java.time.Instant
import scala.math.BigDecimal.RoundingMode

/** Test double that mimics the MySQL repository: one review per (business, user), created /
  * updated / unchanged outcomes, and `stars` / `review_count` kept up to date on the business.
  * Not safe for concurrent writes (the MySQL one is; see the integration tests).
  */
final class InMemoryReviewRepository(
    businesses: Ref[IO, Map[String, Business]],
    reviews: Ref[IO, Map[(String, String), Review]],
    clock: Ref[IO, Long]
) extends ReviewRepository:

  def get(businessId: String, userId: String): IO[Option[Review]] =
    reviews.get.map(_.get((businessId, userId)))

  def list(businessId: String, page: Int, size: Int): IO[Option[ReviewPage]] =
    (businesses.get, reviews.get).flatMapN { (bs, rs) =>
      IO.pure(bs.get(businessId).map { _ =>
        val all = rs.values.filter(_.businessId == businessId).toList.sortBy(r => (-r.updatedAt.toEpochMilli, r.reviewId))
        ReviewPage(all.size.toLong, all.slice((page - 1) * size, page * size))
      })
    }

  def upsert(businessId: String, userId: String, input: ReviewInput): IO[Option[(UpsertOutcome, Review)]] =
    businesses.get.map(_.contains(businessId)).flatMap {
      case false => IO.pure(None)
      case true =>
        for
          now      <- tick
          existing <- get(businessId, userId)
          (outcome, review) = existing match
            case None =>
              val id = f"r-${reviewsCreated(now)}%04d"
              UpsertOutcome.Created -> Review(id, businessId, userId, input.stars, input.text, now, now)
            case Some(r) if r.stars == input.stars && r.text == input.text => UpsertOutcome.Unchanged -> r
            case Some(r) => UpsertOutcome.Updated -> r.copy(stars = input.stars, text = input.text, updatedAt = now)
          _ <- reviews.update(_.updated((businessId, userId), review))
          _ <- refresh(businessId, now).whenA(outcome != UpsertOutcome.Unchanged)
        yield Some(outcome -> review)
    }

  def delete(businessId: String, userId: String): IO[DeleteOutcome] =
    businesses.get.map(_.contains(businessId)).flatMap {
      case false => IO.pure(DeleteOutcome.BusinessNotFound)
      case true =>
        reviews.modify(rs => (rs - ((businessId, userId)), rs.contains((businessId, userId)))).flatMap {
          case false => IO.pure(DeleteOutcome.ReviewNotFound)
          case true  => tick.flatMap(refresh(businessId, _)).as(DeleteOutcome.Deleted)
        }
    }

  /** A strictly increasing clock, one second per write, so ordering by updated_at is deterministic. */
  private def tick: IO[Instant] = clock.updateAndGet(_ + 1000).map(Instant.ofEpochMilli)

  private def reviewsCreated(now: Instant): Long = now.toEpochMilli / 1000

  private def refresh(businessId: String, now: Instant): IO[Unit] =
    reviews.get.flatMap { rs =>
      val stars = rs.values.filter(_.businessId == businessId).map(_.stars).toList
      val avg   = Option.when(stars.nonEmpty)((BigDecimal(stars.sum) / stars.size).setScale(1, RoundingMode.HALF_UP))
      businesses.update(_.updatedWith(businessId)(_.map(_.copy(stars = avg, reviewCount = stars.size, updatedAt = now))))
    }

object InMemoryReviewRepository:
  def create(businesses: InMemoryBusinessRepository): IO[InMemoryReviewRepository] =
    (Ref.of[IO, Map[(String, String), Review]](Map.empty), Ref.of[IO, Long](Instant.parse("2026-11-30T09:00:00Z").toEpochMilli))
      .mapN(InMemoryReviewRepository(businesses.store, _, _))
