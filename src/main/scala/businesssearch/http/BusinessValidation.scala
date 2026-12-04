package businesssearch.http

import businesssearch.domain.{BusinessInput, Location, Source}
import cats.data.ValidatedNel
import cats.syntax.all.*
import io.circe.{Decoder, Json, JsonObject}

final case class FieldError(field: String, message: String)

/** Turns a raw JSON object into a [[BusinessInput]], collecting every error rather than stopping at the first. */
object BusinessValidation:
  type Result[A] = ValidatedNel[FieldError, A]

  val MaxCategories     = 50
  val MaxCategoryLength = 100

  /** Business ids: long enough for ids derived from imported data (e.g. Overture's 36-character ids). */
  private[http] val IdPattern = "^[A-Za-z0-9_-]{1,64}$".r
  /** User ids (X-User-Id), the shape of Yelp ids. */
  private[http] val UserIdPattern = "^[A-Za-z0-9_-]{1,22}$".r
  private val AllowedFields =
    Set("business_id", "name", "address", "city", "state", "postal_code", "location", "categories", "is_open", "source", "source_id")
  private val ReadOnlyFields = Set("stars", "review_count", "updated_at")

  /** @param pathId the id from the URL for PUT, or None for batch items (which must carry `business_id`). */
  def validate(json: Json, pathId: Option[String]): Result[BusinessInput] =
    json.asObject match
      case None      => error("", "must be a JSON object").invalidNel
      case Some(obj) =>
        (
          noUnknownFields(obj),
          businessId(obj, pathId),
          requiredString(obj, "name", 255),
          optionalString(obj, "address", 255),
          optionalString(obj, "city", 100),
          optionalString(obj, "state", 10),
          optionalString(obj, "postal_code", 20),
          location(obj),
          categories(obj),
          typed[Boolean](obj, "is_open", "a boolean").map(_.getOrElse(true)),
          source(obj)
        ).mapN { (_, id, name, address, city, state, postal, loc, cats, isOpen, src) =>
          BusinessInput(id, name, address, city, state, postal, loc, cats, isOpen, src)
        }

  private def error(field: String, message: String) = FieldError(field, message)

  private def noUnknownFields(obj: JsonObject): Result[Unit] =
    obj.keys.toList.filterNot(AllowedFields).traverse_ { key =>
      val message = if ReadOnlyFields(key) then "is read-only" else "is not a known field"
      error(key, message).invalidNel[Unit]
    }

  /** Reads a field of type A. Missing or null gives None; a value of the wrong type is an error. */
  private def typed[A: Decoder](obj: JsonObject, field: String, typeName: String): Result[Option[A]] =
    obj(field).filterNot(_.isNull) match
      case None        => none[A].validNel
      case Some(value) => value.as[A].toOption.map(_.some.validNel).getOrElse(error(field, s"must be $typeName").invalidNel)

  private def optionalString(obj: JsonObject, field: String, maxLength: Int): Result[Option[String]] =
    typed[String](obj, field, "a string").andThen {
      case None => none[String].validNel
      case Some(raw) =>
        val value = raw.trim
        if value.isEmpty then none[String].validNel
        else if value.length > maxLength then error(field, s"max length is $maxLength").invalidNel
        else value.some.validNel
    }

  private def requiredString(obj: JsonObject, field: String, maxLength: Int): Result[String] =
    optionalString(obj, field, maxLength).andThen(_.toValidNel(error(field, "is required")))

  private def businessId(obj: JsonObject, pathId: Option[String]): Result[String] =
    typed[String](obj, "business_id", "a string").andThen { bodyId =>
      (pathId, bodyId) match
        case (Some(p), Some(b)) if p != b => error("business_id", "must match the id in the URL").invalidNel
        case _ =>
          pathId.orElse(bodyId) match
            case None                                   => error("business_id", "is required").invalidNel
            case Some(id) if IdPattern.matches(id)      => id.validNel
            case Some(_) => error("business_id", "must be 1-64 characters of letters, digits, '_' or '-'").invalidNel
    }

  /** `source` and `source_id` come together or not at all. */
  private def source(obj: JsonObject): Result[Option[Source]] =
    (optionalString(obj, "source", 32), optionalString(obj, "source_id", 64)).tupled.andThen {
      case (Some(name), Some(id)) => Source(name, id).some.validNel
      case (None, None)           => none[Source].validNel
      case (Some(_), None)        => error("source_id", "is required when source is given").invalidNel
      case (None, Some(_))        => error("source", "is required when source_id is given").invalidNel
    }

  private def location(obj: JsonObject): Result[Location] =
    obj("location").filterNot(_.isNull) match
      case None => error("location", "is required").invalidNel
      case Some(value) =>
        value.asObject match
          case None => error("location", "must be an object with lat and lon").invalidNel
          case Some(loc) =>
            (coordinate(loc, "lat", 90), coordinate(loc, "lon", 180)).mapN(Location.apply)

  private def coordinate(loc: JsonObject, name: String, limit: Double): Result[Double] =
    val field = s"location.$name"
    loc(name).filterNot(_.isNull) match
      case None => error(field, "is required").invalidNel
      case Some(value) =>
        value.asNumber.map(_.toDouble) match
          case None                                     => error(field, "must be a number").invalidNel
          case Some(d) if d < -limit || d > limit       => error(field, s"must be between ${-limit.toInt} and ${limit.toInt}").invalidNel
          case Some(d)                                  => d.validNel

  private def categories(obj: JsonObject): Result[List[String]] =
    typed[List[Json]](obj, "categories", "an array of strings").andThen {
      case None => List.empty[String].validNel
      case Some(items) if items.size > MaxCategories =>
        error("categories", s"at most $MaxCategories categories are allowed").invalidNel
      case Some(items) =>
        items.zipWithIndex
          .traverse { (item, i) =>
            val field = s"categories[$i]"
            item.asString.map(_.trim) match
              case None                                  => error(field, "must be a string").invalidNel
              case Some(s) if s.isEmpty                  => error(field, "must not be blank").invalidNel
              case Some(s) if s.contains(',')            => error(field, "must not contain commas").invalidNel
              case Some(s) if s.length > MaxCategoryLength => error(field, s"max length is $MaxCategoryLength").invalidNel
              case Some(s)                               => s.validNel
          }
          .map(_.distinct)
    }
