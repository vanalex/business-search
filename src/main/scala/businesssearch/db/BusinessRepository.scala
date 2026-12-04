package businesssearch.db

import businesssearch.domain.*
import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*

import java.time.Instant

trait BusinessRepository:
  /** The stored business with this id, if any. */
  def get(id: String): IO[Option[Business]]

  /** Inserts or updates one business and returns the stored row. */
  def upsert(business: BusinessInput): IO[(UpsertOutcome, Business)]

  /** Upserts all businesses in a single transaction, returning one outcome per input, in order. */
  def upsertMany(businesses: List[BusinessInput]): IO[List[UpsertOutcome]]

/** MySQL implementation. The transactor must be created with `useAffectedRows=true`
  * (see [[Database]]) so that unchanged rows report 0 affected rows.
  */
final class DoobieBusinessRepository(xa: Transactor[IO]) extends BusinessRepository:
  import DoobieBusinessRepository.*

  def get(id: String): IO[Option[Business]] =
    selectById(id).option.transact(xa)

  def upsert(business: BusinessInput): IO[(UpsertOutcome, Business)] =
    (for
      count    <- upsertSql(business).run
      outcome  <- toOutcome(count)
      business <- selectById(business.businessId).unique
    yield (outcome, business)).transact(xa)

  def upsertMany(businesses: List[BusinessInput]): IO[List[UpsertOutcome]] =
    businesses.traverse(b => upsertSql(b).run.flatMap(toOutcome)).transact(xa)

object DoobieBusinessRepository:
  private[db] def categoriesToColumn(categories: List[String]): Option[String] =
    Option.when(categories.nonEmpty)(categories.mkString(", "))

  private[db] def categoriesFromColumn(column: Option[String]): List[String] =
    column.toList.flatMap(_.split(',').toList.map(_.trim).filter(_.nonEmpty))

  // MySQL reports 1 affected row for an insert, 2 for an update and 0 when the
  // existing row already had the same values (with useAffectedRows=true).
  private[db] def toOutcome(affectedRows: Int): ConnectionIO[UpsertOutcome] = affectedRows match
    case 1     => UpsertOutcome.Created.pure[ConnectionIO]
    case 2     => UpsertOutcome.Updated.pure[ConnectionIO]
    case 0     => UpsertOutcome.Unchanged.pure[ConnectionIO]
    case other => new IllegalStateException(s"unexpected affected row count: $other").raiseError[ConnectionIO, UpsertOutcome]

  private def upsertSql(b: BusinessInput): Update0 =
    sql"""
      INSERT INTO business
        (business_id, name, address, city, state, postal_code, latitude, longitude, categories, is_open,
         source, source_id)
      VALUES
        (${b.businessId}, ${b.name}, ${b.address}, ${b.city}, ${b.state}, ${b.postalCode},
         ${b.location.lat}, ${b.location.lon}, ${categoriesToColumn(b.categories)}, ${b.isOpen},
         ${b.source.map(_.name)}, ${b.source.map(_.id)})
      AS new
      ON DUPLICATE KEY UPDATE
        name        = new.name,
        address     = new.address,
        city        = new.city,
        state       = new.state,
        postal_code = new.postal_code,
        latitude    = new.latitude,
        longitude   = new.longitude,
        categories  = new.categories,
        is_open     = new.is_open,
        source      = new.source,
        source_id   = new.source_id
    """.update

  private type Row = (
      String,
      String,
      Option[String],
      Option[String],
      Option[String],
      Option[String],
      Double,
      Double,
      Option[String],
      Boolean,
      Option[String],
      Option[String],
      Option[BigDecimal],
      Int,
      Long
  )

  // updated_at is read as epoch millis so the result does not depend on session time zones.
  private def selectById(id: String): Query0[Business] =
    sql"""
      SELECT business_id, name, address, city, state, postal_code, latitude, longitude,
             categories, is_open, source, source_id, stars, review_count,
             CAST(UNIX_TIMESTAMP(updated_at) * 1000 AS SIGNED)
      FROM business
      WHERE business_id = $id
    """.query[Row].map { case (id, name, address, city, state, postal, lat, lon, cats, open, srcName, srcId, stars, reviews, updatedMs) =>
      Business(
        businessId = id,
        name = name,
        address = address,
        city = city,
        state = state,
        postalCode = postal,
        location = Location(lat, lon),
        categories = categoriesFromColumn(cats),
        isOpen = open,
        source = (srcName, srcId).mapN(Source.apply),
        stars = stars,
        reviewCount = reviews,
        updatedAt = Instant.ofEpochMilli(updatedMs)
      )
    }
