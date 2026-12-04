package businesssearch

import businesssearch.db.BusinessRepository
import businesssearch.domain.*
import cats.effect.{IO, Ref}
import cats.syntax.all.*

import java.time.Instant

/** Test double that mimics MySQL's created / updated / unchanged semantics. */
final class InMemoryBusinessRepository(val store: Ref[IO, Map[String, Business]]) extends BusinessRepository:
  def upsert(input: BusinessInput): IO[(UpsertOutcome, Business)] =
    store.modify { rows =>
      val existing = rows.get(input.businessId)
      val updated = Business(
        businessId = input.businessId,
        name = input.name,
        address = input.address,
        city = input.city,
        state = input.state,
        postalCode = input.postalCode,
        location = input.location,
        categories = input.categories,
        isOpen = input.isOpen,
        source = input.source,
        stars = existing.flatMap(_.stars),
        reviewCount = existing.map(_.reviewCount).getOrElse(0),
        updatedAt = Instant.parse("2026-11-28T12:00:00Z")
      )
      val outcome = existing match
        case None                         => UpsertOutcome.Created
        case Some(row) if row == updated  => UpsertOutcome.Unchanged
        case Some(_)                      => UpsertOutcome.Updated
      (rows.updated(input.businessId, updated), (outcome, updated))
    }

  def upsertMany(inputs: List[BusinessInput]): IO[List[UpsertOutcome]] =
    inputs.traverse(upsert(_).map(_._1))

  def get(id: String): IO[Option[Business]] = store.get.map(_.get(id))

object InMemoryBusinessRepository:
  def create: IO[InMemoryBusinessRepository] =
    Ref.of[IO, Map[String, Business]](Map.empty).map(InMemoryBusinessRepository(_))
