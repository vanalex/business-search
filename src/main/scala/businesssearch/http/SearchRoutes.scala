package businesssearch.http

import businesssearch.domain.SearchFailure
import businesssearch.search.SearchRepository
import cats.data.Validated
import cats.effect.IO
import org.http4s.circe.*
import org.http4s.dsl.io.*
import org.http4s.{HttpRoutes, Response}
import org.slf4j.LoggerFactory

/** GET /v1/search?q=&lat=&lon=&radius=&category=&open=&page=&size= (see [[SearchValidation]]). */
final class SearchRoutes(repo: SearchRepository):
  private val log = LoggerFactory.getLogger(classOf[SearchRoutes])

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] { case req @ GET -> Root / "v1" / "search" =>
    SearchValidation.validate(req.multiParams) match
      case Validated.Invalid(errors) =>
        Problem(BadRequest, "validation", "Invalid search parameters", errors = errors.toList)
      case Validated.Valid(query) =>
        repo.search(query).attempt.flatMap {
          case Right(result) => Ok(JsonCodecs.searchResult(query, result))
          case Left(e: SearchFailure) => failure(e)
          case Left(other)            => IO.raiseError(other)
        }
  }

  private def failure(e: SearchFailure): IO[Response[IO]] =
    IO(log.warn(e.getMessage, e.getCause)) *> (e match
      case _: SearchFailure.Timeout =>
        Problem(GatewayTimeout, "search-timeout", "Search timed out", Some("The search took too long. Try a narrower search or try again."))
      case _: SearchFailure.Unavailable =>
        Problem(ServiceUnavailable, "search-unavailable", "Search unavailable", Some("The search backend is unavailable. Try again later."))
    )
