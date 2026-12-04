package businesssearch.http

import businesssearch.db.ReviewRepository
import businesssearch.domain.{DeleteOutcome, UpsertOutcome}
import cats.data.Validated
import cats.effect.IO
import org.http4s.circe.*
import org.http4s.dsl.io.*
import org.http4s.headers.Location
import org.http4s.{HttpRoutes, Request, Response, Status, Uri}
import org.typelevel.ci.*

/** GET    /v1/businesses/{id}/reviews - a page of the business's reviews
  * GET    /v1/businesses/{id}/review  - the caller's review of the business
  * PUT    /v1/businesses/{id}/review  - create or replace the caller's review (one per user per business)
  * DELETE /v1/businesses/{id}/review  - remove the caller's review
  *
  * The caller is identified by the `X-User-Id` header until the API has real authentication.
  */
final class ReviewRoutes(repo: ReviewRepository):
  import ReviewRoutes.*

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "v1" / "businesses" / id / "reviews"  => list(req, id)
    case req @ GET -> Root / "v1" / "businesses" / id / "review"   => withUser(req)(get(id, _))
    case req @ PUT -> Root / "v1" / "businesses" / id / "review"   => withUser(req)(put(req, id, _))
    case req @ DELETE -> Root / "v1" / "businesses" / id / "review" => withUser(req)(delete(id, _))
  }

  private def list(req: Request[IO], id: String): IO[Response[IO]] =
    ReviewValidation.paging(req.multiParams) match
      case Validated.Invalid(errors) => Problem(BadRequest, "validation", "Invalid parameters", errors = errors.toList)
      case Validated.Valid((page, size)) =>
        ifValidId(id)(repo.list(id, page, size)).flatMap {
          case Some(reviews) => Ok(JsonCodecs.reviewPage(page, size, reviews))
          case None          => businessNotFound
        }

  private def get(id: String, userId: String): IO[Response[IO]] =
    ifValidId(id)(repo.get(id, userId)).flatMap {
      case Some(review) => Ok(JsonCodecs.review(review))
      case None         => reviewNotFound
    }

  private def put(req: Request[IO], id: String, userId: String): IO[Response[IO]] =
    JsonBody(req) { json =>
      ReviewValidation.validate(json) match
        case Validated.Invalid(errors) => Problem.validation("Invalid review", errors.toList)
        case Validated.Valid(input) =>
          ifValidId(id)(repo.upsert(id, userId, input)).flatMap {
            case None                                  => businessNotFound
            case Some((UpsertOutcome.Created, review)) => Created(JsonCodecs.review(review), Location(reviewUri(id)))
            case Some((_, review))                     => Ok(JsonCodecs.review(review))
          }
    }

  private def delete(id: String, userId: String): IO[Response[IO]] =
    val outcome = if BusinessValidation.IdPattern.matches(id) then repo.delete(id, userId) else IO.pure(DeleteOutcome.BusinessNotFound)
    outcome.flatMap {
      case DeleteOutcome.Deleted          => NoContent()
      case DeleteOutcome.ReviewNotFound   => reviewNotFound
      case DeleteOutcome.BusinessNotFound => businessNotFound
    }

object ReviewRoutes:
  val UserIdHeader: CIString = ci"X-User-Id"

  def reviewUri(businessId: String): Uri = Uri.unsafeFromString("/v1/businesses") / businessId / "review"

  /** Ids that can never exist are treated as unknown businesses without a database lookup. */
  private def ifValidId[A](id: String)(lookup: IO[Option[A]]): IO[Option[A]] =
    if BusinessValidation.IdPattern.matches(id) then lookup else IO.pure(None)

  private def withUser(req: Request[IO])(f: String => IO[Response[IO]]): IO[Response[IO]] =
    req.headers.get(UserIdHeader).map(_.head.value.trim) match
      case Some(userId) if BusinessValidation.UserIdPattern.matches(userId) => f(userId)
      case Some(_) =>
        Problem(Status.Unauthorized, "unauthenticated", "Invalid user id", Some("X-User-Id must be 1-22 characters of letters, digits, '_' or '-'."))
      case None =>
        Problem(Status.Unauthorized, "unauthenticated", "Missing user id", Some("Send the id of the reviewing user in the X-User-Id header."))

  private val businessNotFound: IO[Response[IO]] =
    Problem(NotFound, "not-found", "Business not found", Some("No business exists with this id."))

  private val reviewNotFound: IO[Response[IO]] =
    Problem(NotFound, "not-found", "Review not found", Some("This user has not reviewed this business."))
