package businesssearch.http

import businesssearch.domain.{GeoFilter, Location, SearchQuery, SearchSort}
import cats.data.ValidatedNel
import cats.syntax.all.*

/** Turns the query parameters of `GET /v1/search` into a [[SearchQuery]], collecting every error.
  *
  * A blank value (`?open=`) counts as absent, so HTML forms can leave fields empty.
  */
object SearchValidation:
  type Result[A] = ValidatedNel[FieldError, A]

  val MaxQueryLength      = 200
  val DefaultPageSize     = 10
  val MaxPageSize         = 50
  val MaxResultWindow     = 1000 // page * size
  val DefaultRadiusMeters = 5000.0
  val MaxRadiusMeters     = 50000.0
  val MaxCategories       = 20

  private val Known  = Set("q", "lat", "lon", "radius", "category", "open", "page", "size", "sort")
  private val Radius = """^(\d+(?:\.\d+)?)(m|km)$""".r

  def validate(params: Map[String, collection.Seq[String]]): Result[SearchQuery] =
    val present = params.view.mapValues(_.toList.map(_.trim).filter(_.nonEmpty)).filter(_._2.nonEmpty).toMap

    def single(name: String): Result[Option[String]] = present.get(name) match
      case None             => none[String].validNel
      case Some(one :: Nil) => one.some.validNel
      case Some(_)          => error(name, "must be given at most once").invalidNel

    (
      unknown(params.keySet),
      text(single("q")),
      geo(single("lat"), single("lon"), single("radius")),
      categories(present.getOrElse("category", Nil)),
      open(single("open")),
      paging(single("page"), single("size")),
      sort(single("sort"))
    ).tupled.andThen { (_, text, geo, categories, open, paging, sort) =>
      if sort == SearchSort.Distance && geo.isEmpty then error("sort", "distance requires lat and lon").invalidNel
      else SearchQuery(text, geo, categories, open, page = paging._1, size = paging._2, sort = sort).validNel
    }

  private def error(field: String, message: String) = FieldError(field, message)

  private def unknown(keys: Set[String]): Result[Unit] =
    keys.toList.sorted.filterNot(Known).traverse_(key => error(key, "is not a known parameter").invalidNel[Unit])

  private def text(raw: Result[Option[String]]): Result[Option[String]] =
    raw.andThen {
      case Some(q) if q.codePointCount(0, q.length) > MaxQueryLength => error("q", s"max length is $MaxQueryLength").invalidNel
      case other                                                     => other.validNel
    }

  private def coordinate(name: String, limit: Double)(raw: Result[Option[String]]): Result[Option[Double]] =
    raw.andThen {
      case None => none[Double].validNel
      case Some(s) =>
        s.toDoubleOption.filter(_.isFinite) match
          case None                                => error(name, "must be a number").invalidNel
          case Some(d) if d < -limit || d > limit  => error(name, s"must be between ${-limit.toInt} and ${limit.toInt}").invalidNel
          case Some(d)                             => d.some.validNel
    }

  private def radius(raw: Result[Option[String]]): Result[Option[Double]] =
    raw.andThen {
      case None => none[Double].validNel
      case Some(Radius(number, unit)) =>
        val meters = number.toDouble * (if unit == "km" then 1000 else 1)
        if meters <= 0 then error("radius", "must be greater than 0").invalidNel
        else if meters > MaxRadiusMeters then error("radius", s"must be at most ${(MaxRadiusMeters / 1000).toInt}km").invalidNel
        else meters.some.validNel
      case Some(_) => error("radius", "must be a distance in m or km, like 500m or 2km").invalidNel
    }

  private def geo(lat: Result[Option[String]], lon: Result[Option[String]], rad: Result[Option[String]]): Result[Option[GeoFilter]] =
    (coordinate("lat", 90)(lat), coordinate("lon", 180)(lon), radius(rad)).tupled.andThen {
      case (Some(la), Some(lo), r) => GeoFilter(Location(la, lo), r.getOrElse(DefaultRadiusMeters)).some.validNel
      case (None, None, None)      => none[GeoFilter].validNel
      case (None, None, Some(_))   => error("radius", "requires lat and lon").invalidNel
      case (Some(_), None, _)      => error("lon", "is required when lat is given").invalidNel
      case (None, Some(_), _)      => error("lat", "is required when lon is given").invalidNel
    }

  private def categories(values: List[String]): Result[List[String]] =
    val distinct = values.distinct
    if distinct.size > MaxCategories then error("category", s"at most $MaxCategories categories are allowed").invalidNel
    else
      distinct.traverse { c =>
        if c.length > BusinessValidation.MaxCategoryLength then
          error("category", s"max length is ${BusinessValidation.MaxCategoryLength}").invalidNel
        else c.validNel
      }

  private def open(raw: Result[Option[String]]): Result[Option[Boolean]] =
    raw.andThen {
      case None          => none[Boolean].validNel
      case Some("true")  => true.some.validNel
      case Some("false") => false.some.validNel
      case Some(_)       => error("open", "must be true or false").invalidNel
    }

  private def sort(raw: Result[Option[String]]): Result[SearchSort] =
    raw.andThen {
      case None | Some("relevance") => SearchSort.Relevance.validNel
      case Some("distance")         => SearchSort.Distance.validNel
      case Some(_)                  => error("sort", "must be relevance or distance").invalidNel
    }

  private def paging(page: Result[Option[String]], size: Result[Option[String]]): Result[(Int, Int)] =
    val p = page.andThen {
      case None => 1.validNel
      case Some(s) =>
        s.toIntOption.filter(_ >= 1).toValidNel(error("page", "must be a positive integer"))
    }
    val sz = size.andThen {
      case None => DefaultPageSize.validNel
      case Some(s) =>
        s.toIntOption.filter(n => n >= 1 && n <= MaxPageSize).toValidNel(error("size", s"must be an integer from 1 to $MaxPageSize"))
    }
    (p, sz).tupled.andThen { (p, sz) =>
      if p.toLong * sz > MaxResultWindow then
        error("page", s"page × size must be at most $MaxResultWindow; narrow the search instead of paging further").invalidNel
      else (p, sz).validNel
    }
