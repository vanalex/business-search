package businesssearch.db

import businesssearch.domain.*
import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*

import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

trait ReviewRepository:
  /** The review this user wrote for this business, if any. */
  def get(businessId: String, userId: String): IO[Option[Review]]

  /** A page of the business's reviews, most recently updated first; None when the business does not exist. */
  def list(businessId: String, page: Int, size: Int): IO[Option[ReviewPage]]

  /** Creates or replaces the user's review of the business and updates the business's `stars` and
    * `review_count` in the same transaction. None when the business does not exist.
    */
  def upsert(businessId: String, userId: String, input: ReviewInput): IO[Option[(UpsertOutcome, Review)]]

  /** Removes the user's review of the business and updates the business's `stars` and `review_count`. */
  def delete(businessId: String, userId: String): IO[DeleteOutcome]

/** MySQL implementation. Like [[DoobieBusinessRepository]], it needs `useAffectedRows=true`.
  *
  * Every write first locks the business row (`SELECT … FOR UPDATE`). That serialises concurrent
  * review writes for the same business, so the recalculated `stars` / `review_count` always
  * reflect every committed review, and it checks that the business exists (there is no foreign key).
  *
  * A write that changes a review also sets the business's `updated_at`, even when the rating
  * stays the same, so CDC emits a business event and the search index can pick up the change.
  */
final class DoobieReviewRepository(xa: Transactor[IO], newId: IO[String] = ReviewIds.random) extends ReviewRepository:
  import DoobieReviewRepository.*

  def get(businessId: String, userId: String): IO[Option[Review]] =
    selectOne(businessId, userId).option.transact(xa)

  def list(businessId: String, page: Int, size: Int): IO[Option[ReviewPage]] =
    val offset = (page.toLong - 1) * size
    businessExists(businessId)
      .flatMap {
        case false => none[ReviewPage].pure[ConnectionIO]
        case true =>
          (
            sql"SELECT COUNT(*) FROM review WHERE business_id = $businessId".query[Long].unique,
            (selectReview ++ fr"WHERE business_id = $businessId ORDER BY updated_at DESC, review_id LIMIT $size OFFSET $offset")
              .query[Row]
              .map(toReview)
              .to[List]
          ).mapN(ReviewPage.apply).map(_.some)
      }
      .transact(xa)

  def upsert(businessId: String, userId: String, input: ReviewInput): IO[Option[(UpsertOutcome, Review)]] =
    newId.flatMap { reviewId =>
      lockBusiness(businessId)
        .flatMap {
          case false => none[(UpsertOutcome, Review)].pure[ConnectionIO]
          case true =>
            for
              count   <- upsertSql(reviewId, businessId, userId, input).run
              outcome <- DoobieBusinessRepository.toOutcome(count)
              _       <- refreshBusiness(businessId).run.whenA(outcome != UpsertOutcome.Unchanged)
              review  <- selectOne(businessId, userId).unique
            yield (outcome, review).some
        }
        .transact(xa)
    }

  def delete(businessId: String, userId: String): IO[DeleteOutcome] =
    lockBusiness(businessId)
      .flatMap {
        case false => DeleteOutcome.BusinessNotFound.pure[ConnectionIO]
        case true =>
          sql"DELETE FROM review WHERE business_id = $businessId AND user_id = $userId".update.run.flatMap {
            case 0 => DeleteOutcome.ReviewNotFound.pure[ConnectionIO]
            case _ => refreshBusiness(businessId).run.as(DeleteOutcome.Deleted)
          }
      }
      .transact(xa)

object DoobieReviewRepository:
  private def businessExists(id: String): ConnectionIO[Boolean] =
    sql"SELECT 1 FROM business WHERE business_id = $id".query[Int].option.map(_.isDefined)

  private def lockBusiness(id: String): ConnectionIO[Boolean] =
    sql"SELECT 1 FROM business WHERE business_id = $id FOR UPDATE".query[Int].option.map(_.isDefined)

  // created_at is a DATETIME holding UTC; it is set once and kept when the review is edited.
  // MySQL reports 1 affected row for a new review, 2 for a changed one and 0 for an identical one.
  private def upsertSql(reviewId: String, businessId: String, userId: String, r: ReviewInput): Update0 =
    sql"""
      INSERT INTO review (review_id, business_id, user_id, stars, text, created_at)
      VALUES ($reviewId, $businessId, $userId, ${r.stars}, ${r.text}, UTC_TIMESTAMP())
      AS new
      ON DUPLICATE KEY UPDATE
        stars = new.stars,
        text  = new.text
    """.update

  /** Recalculates the business's rating from its reviews (NULL stars once it has none). */
  private def refreshBusiness(id: String): Update0 =
    sql"""
      UPDATE business
      SET review_count = (SELECT COUNT(*) FROM review WHERE business_id = $id),
          stars        = (SELECT ROUND(AVG(stars), 1) FROM review WHERE business_id = $id),
          updated_at   = CURRENT_TIMESTAMP(3)
      WHERE business_id = $id
    """.update

  private type Row = (String, String, String, Int, Option[String], Long, Long)

  // created_at (DATETIME, UTC) as epoch seconds and updated_at (TIMESTAMP) as epoch millis,
  // so the result does not depend on the session time zone.
  private val selectReview: Fragment =
    fr"""
      SELECT review_id, business_id, user_id, stars, text,
             TIMESTAMPDIFF(SECOND, '1970-01-01 00:00:00', created_at),
             CAST(UNIX_TIMESTAMP(updated_at) * 1000 AS SIGNED)
      FROM review
    """

  private def selectOne(businessId: String, userId: String): Query0[Review] =
    (selectReview ++ fr"WHERE business_id = $businessId AND user_id = $userId").query[Row].map(toReview)

  private def toReview(row: Row): Review =
    val (id, business, user, stars, text, createdSec, updatedMs) = row
    Review(id, business, user, stars, text, Instant.ofEpochSecond(createdSec), Instant.ofEpochMilli(updatedMs))

/** Review ids: 22 URL-safe characters (128 random bits), the same shape as Yelp ids. */
object ReviewIds:
  private val rng     = new SecureRandom()
  private val encoder = Base64.getUrlEncoder.withoutPadding()

  val random: IO[String] = IO {
    val bytes = new Array[Byte](16)
    rng.nextBytes(bytes)
    encoder.encodeToString(bytes)
  }
