package businesssearch.http

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import org.http4s.circe.*
import org.http4s.headers.`Content-Type`
import org.http4s.{MediaType, Response, Status}

/** Error responses in RFC 9457 `application/problem+json` format. */
object Problem:
  private val problemJson = MediaType.unsafeParse("application/problem+json")

  def apply(status: Status, kind: String, title: String, detail: Option[String] = None, errors: List[FieldError] = Nil): IO[Response[IO]] =
    val body = Json
      .obj(
        "type"   -> s"https://business-search/errors/$kind".asJson,
        "title"  -> title.asJson,
        "status" -> status.code.asJson,
        "detail" -> detail.asJson,
        "errors" -> Option.when(errors.nonEmpty)(errors.map(JsonCodecs.fieldError)).asJson
      )
      .dropNullValues
    IO.pure(Response[IO](status).withEntity(body).withContentType(`Content-Type`(problemJson)))

  def malformedJson(detail: String): IO[Response[IO]] =
    Problem(Status.BadRequest, "malformed-json", "Request body is not valid JSON", Some(detail))

  def validation(title: String, errors: List[FieldError]): IO[Response[IO]] =
    Problem(Status.UnprocessableContent, "validation", title, errors = errors)
