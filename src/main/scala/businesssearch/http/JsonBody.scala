package businesssearch.http

import cats.effect.IO
import io.circe.Json
import org.http4s.circe.*
import org.http4s.{Request, Response}

/** Parses a request body as JSON, answering 400 with a problem document when it is not. */
private[http] object JsonBody:
  def apply(req: Request[IO])(f: Json => IO[Response[IO]]): IO[Response[IO]] =
    req.attemptAs[Json].value.flatMap {
      case Left(failure) => Problem.malformedJson(failure.message)
      case Right(json)   => f(json)
    }
