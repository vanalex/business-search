package businesssearch.http

import businesssearch.domain.*
import cats.data.Validated

class SearchValidationSuite extends munit.FunSuite:

  private def validate(params: (String, String)*) =
    SearchValidation.validate(params.groupMap(_._1)(_._2))

  private def valid(params: (String, String)*): SearchQuery =
    validate(params*) match
      case Validated.Valid(q)        => q
      case Validated.Invalid(errors) => fail(s"expected valid, got $errors")

  private def errors(params: (String, String)*): List[FieldError] =
    validate(params*) match
      case Validated.Valid(q)        => fail(s"expected errors, got $q")
      case Validated.Invalid(errors) => errors.toList

  test("no parameters lists everything, first page of 10") {
    assertEquals(valid(), SearchQuery.default)
  }

  test("all parameters") {
    val q = valid(
      "q" -> " pizza ", "lat" -> "37.788", "lon" -> "-122.4075", "radius" -> "1.5km",
      "category" -> "Italian", "category" -> "Pizza", "open" -> "true", "page" -> "2", "size" -> "20"
    )
    assertEquals(q, SearchQuery(Some("pizza"), Some(GeoFilter(Location(37.788, -122.4075), 1500)), List("Italian", "Pizza"), Some(true), 2, 20))
    assertEquals(q.from, 20)
  }

  test("lat/lon without radius uses the default radius; radius in metres") {
    assertEquals(valid("lat" -> "1", "lon" -> "2").geo, Some(GeoFilter(Location(1, 2), 5000)))
    assertEquals(valid("lat" -> "1", "lon" -> "2", "radius" -> "250m").geo.map(_.radiusMeters), Some(250.0))
  }

  test("blank values count as absent") {
    assertEquals(valid("q" -> "  ", "open" -> "", "category" -> " "), SearchQuery.default)
  }

  test("collects every error at once") {
    val errs = errors("lat" -> "north", "radius" -> "far", "open" -> "yes", "size" -> "500", "colour" -> "red")
    assertEquals(errs.map(_.field).toSet, Set("lat", "radius", "open", "size", "colour"))
  }

  test("coordinates must be in range and finite") {
    assertEquals(errors("lat" -> "91", "lon" -> "0").map(_.field), List("lat"))
    assertEquals(errors("lat" -> "0", "lon" -> "-181").map(_.field), List("lon"))
    assertEquals(errors("lat" -> "NaN", "lon" -> "0").map(_.message), List("must be a number"))
  }

  test("lat and lon go together; radius needs both") {
    assertEquals(errors("lat" -> "1").map(e => (e.field, e.message)), List("lon" -> "is required when lat is given"))
    assertEquals(errors("lon" -> "1").map(_.field), List("lat"))
    assertEquals(errors("radius" -> "1km").map(e => (e.field, e.message)), List("radius" -> "requires lat and lon"))
  }

  test("radius format and limits") {
    def radiusError(r: String) = errors("lat" -> "1", "lon" -> "1", "radius" -> r).map(_.field)
    assertEquals(radiusError("0km"), List("radius"))
    assertEquals(radiusError("51km"), List("radius"))
    assertEquals(radiusError("10"), List("radius"))
    assertEquals(radiusError("-1km"), List("radius"))
    assertEquals(radiusError("1 mile"), List("radius"))
    assertEquals(valid("lat" -> "1", "lon" -> "1", "radius" -> "50km").geo.map(_.radiusMeters), Some(50000.0))
  }

  test("single-valued parameters may not repeat") {
    assertEquals(errors("q" -> "a", "q" -> "b").map(e => (e.field, e.message)), List("q" -> "must be given at most once"))
  }

  test("repeated categories are de-duplicated; too many is an error") {
    assertEquals(valid("category" -> "Bars", "category" -> "Bars").categories, List("Bars"))
    val many = (1 to 21).map(i => "category" -> s"c$i")
    assertEquals(errors(many*).map(_.field), List("category"))
  }

  test("q length counts code points") {
    assertEquals(valid("q" -> "🍕" * 200).text.map(_.length), Some(400))
    assertEquals(errors("q" -> "a" * 201).map(_.field), List("q"))
  }

  test("paging limits") {
    assertEquals(errors("page" -> "0").map(_.field), List("page"))
    assertEquals(errors("size" -> "0").map(_.field), List("size"))
    assertEquals(errors("size" -> "51").map(_.field), List("size"))
    assertEquals(errors("page" -> "99999999999").map(_.field), List("page"))
    assertEquals(valid("page" -> "20", "size" -> "50").page, 20)
    assertEquals(errors("page" -> "21", "size" -> "50").map(_.field), List("page"))
  }

  test("sort: relevance by default, distance only with a location") {
    assertEquals(valid().sort, SearchSort.Relevance)
    assertEquals(valid("sort" -> "relevance").sort, SearchSort.Relevance)
    assertEquals(valid("lat" -> "1", "lon" -> "2", "sort" -> "distance").sort, SearchSort.Distance)
    assertEquals(valid("sort" -> " ").sort, SearchSort.Relevance)
    assertEquals(errors("sort" -> "distance").map(e => (e.field, e.message)), List("sort" -> "distance requires lat and lon"))
    assertEquals(errors("sort" -> "rating").map(e => (e.field, e.message)), List("sort" -> "must be relevance or distance"))
    assertEquals(errors("sort" -> "distance", "sort" -> "relevance").map(_.field), List("sort"))
  }

  test("sort=distance with other invalid parameters reports those, not a missing location") {
    assertEquals(errors("lat" -> "1", "lon" -> "2", "sort" -> "distance", "size" -> "0").map(_.field), List("size"))
  }
