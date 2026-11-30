package businesssearch.http

import businesssearch.domain.ReviewInput
import cats.data.ValidatedNel
import cats.syntax.all.*
import io.circe.{Json, JsonObject}

/** Validates review bodies and the paging parameters of the review list, collecting every error. */
object ReviewValidation:
  type Result[A] = ValidatedNel[FieldError, A]

  val MaxTextLength   = 5000
  val DefaultPageSize = 10
  val MaxPageSize     = 50

  private val AllowedFields  = Set("stars", "text")
  private val ReadOnlyFields = Set("review_id", "business_id", "user_id", "created_at", "updated_at")
  private val ListParams     = Set("page", "size")

  def validate(json: Json): Result[ReviewInput] =
    json.asObject match
      case None      => FieldError("", "must be a JSON object").invalidNel
      case Some(obj) => (noUnknownFields(obj), stars(obj), text(obj)).mapN((_, stars, text) => ReviewInput(stars, text))

  /** `page` (from 1) and `size` (1 to [[MaxPageSize]]) of `GET /v1/businesses/{id}/reviews`. Blank values count as absent. */
  def paging(params: Map[String, collection.Seq[String]]): Result[(Int, Int)] =
    val present = params.view.mapValues(_.toList.map(_.trim).filter(_.nonEmpty)).filter(_._2.nonEmpty).toMap

    def int(name: String, default: Int, max: Int, message: String): Result[Int] = present.get(name) match
      case None             => default.validNel
      case Some(one :: Nil) => one.toIntOption.filter(n => n >= 1 && n <= max).toValidNel(FieldError(name, message))
      case Some(_)          => FieldError(name, "must be given at most once").invalidNel

    (
      params.keySet.toList.sorted.filterNot(ListParams).traverse_(k => FieldError(k, "is not a known parameter").invalidNel[Unit]),
      int("page", 1, Int.MaxValue, "must be a positive integer"),
      int("size", DefaultPageSize, MaxPageSize, s"must be an integer from 1 to $MaxPageSize")
    ).mapN((_, page, size) => (page, size))

  private def noUnknownFields(obj: JsonObject): Result[Unit] =
    obj.keys.toList.filterNot(AllowedFields).traverse_ { key =>
      FieldError(key, if ReadOnlyFields(key) then "is read-only" else "is not a known field").invalidNel[Unit]
    }

  private def stars(obj: JsonObject): Result[Int] =
    obj("stars").filterNot(_.isNull) match
      case None => FieldError("stars", "is required").invalidNel
      case Some(value) =>
        value.asNumber
          .flatMap(_.toInt)
          .filter(s => s >= 1 && s <= 5)
          .toValidNel(FieldError("stars", "must be a whole number from 1 to 5"))

  /** Optional; trimmed, and blank counts as no text. The limit counts characters (code points), not UTF-16 units. */
  private def text(obj: JsonObject): Result[Option[String]] =
    obj("text").filterNot(_.isNull) match
      case None => none[String].validNel
      case Some(value) =>
        value.asString.map(_.trim) match
          case None                                                     => FieldError("text", "must be a string").invalidNel
          case Some("")                                                 => none[String].validNel
          case Some(s) if s.codePointCount(0, s.length) > MaxTextLength => FieldError("text", s"max length is $MaxTextLength").invalidNel
          case Some(s)                                                  => s.some.validNel
