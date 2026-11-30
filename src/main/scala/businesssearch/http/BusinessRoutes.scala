package businesssearch.http

import businesssearch.db.BusinessRepository
import businesssearch.domain.{BusinessInput, UpsertOutcome}
import cats.data.Validated
import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import org.http4s.circe.*
import org.http4s.dsl.io.*
import org.http4s.headers.Location
import org.http4s.{HttpRoutes, Request, Response, Uri}

/** GET /v1/businesses/{id}  - one business, as stored in MySQL
  * PUT /v1/businesses/{id}  - idempotent upsert of one business
  * POST /v1/businesses/batch - upsert up to [[BusinessRoutes.MaxBatchSize]] businesses
  */
final class BusinessRoutes(repo: BusinessRepository):
  import BusinessRoutes.*

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "v1" / "businesses" / id          => get(id)
    case req @ PUT -> Root / "v1" / "businesses" / id   => put(req, id)
    case req @ POST -> Root / "v1" / "businesses" / "batch" => batch(req)
  }

  /** Ids that can never exist (wrong length or characters) are answered with 404 without a database lookup. */
  private def get(id: String): IO[Response[IO]] =
    val found = if BusinessValidation.IdPattern.matches(id) then repo.get(id) else IO.pure(None)
    found.flatMap {
      case Some(business) => Ok(JsonCodecs.business(business))
      case None           => notFound
    }

  private def put(req: Request[IO], id: String): IO[Response[IO]] =
    withJsonBody(req) { json =>
      BusinessValidation.validate(json, pathId = Some(id)) match
        case Validated.Invalid(errors) => Problem.validation("Invalid business", errors.toList)
        case Validated.Valid(input) =>
          repo.upsert(input).flatMap { (outcome, business) =>
            val body = JsonCodecs.business(business)
            if outcome == UpsertOutcome.Created then
              Created(body, Location(Uri.unsafeFromString("/v1/businesses") / business.businessId))
            else Ok(body)
          }
    }

  private def batch(req: Request[IO]): IO[Response[IO]] =
    withJsonBody(req) { json =>
      json.asObject.flatMap(_("items")).flatMap(_.asArray) match
        case None =>
          Problem.validation("Invalid batch", List(FieldError("items", "is required and must be an array")))
        case Some(items) if items.isEmpty =>
          Problem.validation("Invalid batch", List(FieldError("items", "must not be empty")))
        case Some(items) if items.size > MaxBatchSize =>
          Problem(
            PayloadTooLarge,
            "batch-too-large",
            "Batch too large",
            Some(s"A batch accepts at most $MaxBatchSize items, got ${items.size}. Use the bulk import job for larger loads.")
          )
        case Some(items) => processBatch(items.toList)
    }

  private def processBatch(items: List[Json]): IO[Response[IO]] =
    val checked = markDuplicates(items.map(item => (rawId(item), BusinessValidation.validate(item, pathId = None))))
    val valid   = checked.collect { case (_, Right(input)) => input }

    repo.upsertMany(valid).flatMap { outcomes =>
      val outcomeById = valid.map(_.businessId).zip(outcomes).toMap
      val results = checked.map {
        case (_, Right(input)) =>
          Json.obj("business_id" -> input.businessId.asJson, "status" -> JsonCodecs.outcome(outcomeById(input.businessId)).asJson)
        case (id, Left(errors)) =>
          Json.obj("business_id" -> id.asJson, "status" -> "rejected".asJson, "errors" -> errors.map(JsonCodecs.fieldError).asJson)
      }
      Ok(
        Json.obj(
          "accepted" -> valid.size.asJson,
          "rejected" -> (checked.size - valid.size).asJson,
          "results"  -> results.asJson
        )
      )
    }

  /** Parses the body as JSON, answering 400 with a problem document when it is not. */
  private def withJsonBody(req: Request[IO])(f: Json => IO[Response[IO]]): IO[Response[IO]] =
    req.attemptAs[Json].value.flatMap {
      case Left(failure) => Problem.malformedJson(failure.message)
      case Right(json)   => f(json)
    }

object BusinessRoutes:
  val MaxBatchSize = 500

  private type Checked = (Option[String], Either[List[FieldError], BusinessInput])

  private val notFound: IO[Response[IO]] =
    Problem(NotFound, "not-found", "Business not found", Some("No business exists with this id."))

  private def rawId(item: Json): Option[String] =
    item.asObject.flatMap(_("business_id")).flatMap(_.asString)

  /** Rejects every item whose business_id already appeared earlier in the batch. */
  private def markDuplicates(items: List[(Option[String], BusinessValidation.Result[BusinessInput])]): List[Checked] =
    items
      .foldLeft((Set.empty[String], List.empty[Checked])) { case ((seen, acc), (id, result)) =>
        result.toEither.left.map(_.toList) match
          case Right(input) if seen(input.businessId) =>
            (seen, (id, Left(List(FieldError("business_id", "appears more than once in this batch")))) :: acc)
          case Right(input) => (seen + input.businessId, (id, Right(input)) :: acc)
          case Left(errors) => (seen, (id, Left(errors)) :: acc)
      }
      ._2
      .reverse
