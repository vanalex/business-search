package businesssearch.it

import businesssearch.config.OpenSearchConfig
import businesssearch.http.SearchRoutes
import businesssearch.search.OpenSearchRepository
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.*
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.headers.`Content-Type`
import org.http4s.implicits.*

import java.nio.file.Files
import scala.concurrent.duration.*

/** The real search routes and repository against OpenSearch in a container, with the index
  * template from docker/opensearch. Documents are indexed directly, shaped exactly like the
  * indexer's output (BusinessEvents.document); CDC and the indexer are not part of this test.
  */
class SearchApiIntegrationSuite extends CatsEffectSuite:

  override val munitIOTimeout: Duration = 4.minutes

  private val Index  = "businesses"
  private val config = OpenSearchConfig("unused", Index, queryTimeout = 2.seconds, requestTimeout = 5.seconds)

  private final case class Env(client: Client[IO], baseUri: Uri):
    def app(index: String = Index, uri: Uri = baseUri): HttpApp[IO] =
      SearchRoutes(OpenSearchRepository(client, uri, config.copy(index = index))).routes.orNotFound

  // Union Square, San Francisco. 0.001° of latitude is about 111 m.
  private val Lat = 37.788
  private val Lon = -122.4075

  private def doc(
      id: String,
      name: String,
      lat: Double,
      lon: Double,
      categories: List[String],
      stars: Option[Double],
      open: Boolean = true,
      reviewText: Option[String] = None
  ): Json = Json
    .obj(
      "business_id"  -> id.asJson,
      "name"         -> name.asJson,
      "address"      -> "1 Example St".asJson,
      "city"         -> "San Francisco".asJson,
      "state"        -> "CA".asJson,
      "postal_code"  -> "94108".asJson,
      "location"     -> Json.obj("lat" -> lat.asJson, "lon" -> lon.asJson),
      "categories"   -> categories.asJson,
      "stars"        -> stars.asJson,
      "review_count" -> 3.asJson,
      "is_open"      -> open.asJson,
      "review_text"  -> reviewText.asJson,
      "updated_at"   -> "2026-11-28T19:57:03.569Z".asJson
    )
    .dropNullValues

  private val docs = List(
    doc("it-pizza-near", "Union Pizza", Lat + 0.001, Lon, List("Restaurants", "Pizza"), Some(4.0)),
    doc("it-pizza-far", "Mission Pizza", Lat - 0.027, Lon, List("Restaurants", "Pizza"), Some(4.0)),
    doc("it-pizza-closed", "Closed Pizza", Lat, Lon + 0.001, List("Restaurants", "Pizza"), Some(5.0), open = false),
    doc("it-coffee", "Union Coffee", Lat + 0.0005, Lon + 0.0005, List("Coffee & Tea"), None),
    doc("it-tacos-good", "Twin Tacos North", Lat + 0.002, Lon + 0.002, List("Restaurants", "Mexican"), Some(4.5)),
    doc("it-tacos-bad", "Twin Tacos South", Lat + 0.002, Lon + 0.002, List("Restaurants", "Mexican"), Some(1.5)),
    doc("it-hidden", "Hidden Spot", Lat + 0.003, Lon, List("Restaurants"), Some(4.0), reviewText = Some("Quiet room, great carbonara.")),
    doc("it-doner", "Berliner Döner", Lat - 0.015, Lon, List("Restaurants", "Imbiss"), Some(4.0), reviewText = Some("Best café on the block.")),
    // Alexanderplatz, Berlin: the same place and rating, one name a correct match for "pizza", one only a near miss.
    doc("it-berlin-pizza", "Mitte Pizza", 52.5219, 13.4132, List("Restaurants"), Some(4.0)),
    doc("it-berlin-piazza", "Mitte Piazza", 52.5219, 13.4132, List("Restaurants"), Some(4.0)),
    doc("it-sushi-ny", "Pizza and Sushi NYC", 40.7128, -74.0060, List("Restaurants", "Pizza", "Sushi Bars"), Some(4.0)),
    // Taveuni, Fiji, where the ±180° meridian crosses land: two businesses either side of it, one 10 km away.
    doc("it-dateline-east", "Dateline East Cafe", -16.8, 179.995, List("Cafes"), Some(3.0)),
    doc("it-dateline-west", "Dateline West Cafe", -16.8, -179.992, List("Cafes"), Some(5.0)),
    doc("it-dateline-far", "Dateline Far Cafe", -16.8, 179.9, List("Cafes"), Some(5.0)),
    // 0.01° from the North Pole on opposite meridians: 2.2 km apart, over the pole.
    doc("it-pole-a", "Pole Station A", 89.99, 0.0, List("Research"), Some(4.0)),
    doc("it-pole-b", "Pole Station B", 89.99, 180.0, List("Research"), Some(4.0))
  )

  private val env = ResourceSuiteLocalFixture(
    "opensearch",
    for
      container <- OpenSearchContainer.resource
      client    <- EmberClientBuilder.default[IO].withTimeout(30.seconds).build
      baseUri    = Uri.unsafeFromString(container.url)
      _         <- Resource.eval(installTemplate(client, baseUri) *> bulkIndex(client, baseUri, docs))
    yield Env(client, baseUri)
  )

  override def munitFixtures = List(env)

  private def installTemplate(client: Client[IO], base: Uri): IO[Unit] =
    val template = Files.readString(RepoFiles("docker/opensearch/business-template.json"))
    val req = Request[IO](Method.PUT, base / "_index_template" / "businesses")
      .withEntity(template)(using EntityEncoder.stringEncoder[IO])
      .withContentType(`Content-Type`(MediaType.application.json))
    client.expect[String](req).void

  private def bulkIndex(client: Client[IO], base: Uri, docs: List[Json]): IO[Unit] =
    val ndjson = docs.flatMap { d =>
      val id = d.hcursor.get[String]("business_id").toOption.get
      List(Json.obj("index" -> Json.obj("_index" -> Index.asJson, "_id" -> id.asJson)).noSpaces, d.noSpaces)
    }.mkString("", "\n", "\n")
    val req = Request[IO](Method.POST, (base / "_bulk").withQueryParam("refresh", "true"))
      .withEntity(ndjson)(using EntityEncoder.stringEncoder[IO])
      .withContentType(`Content-Type`(MediaType.unsafeParse("application/x-ndjson")))
    client.expect[Json](req).flatMap { resp =>
      IO.raiseWhen(resp.hcursor.get[Boolean]("errors").getOrElse(true))(new IllegalStateException(s"bulk failed: $resp"))
    }

  private def search(uri: Uri, app: HttpApp[IO] = env().app()): IO[(Status, Json)] =
    app.run(Request[IO](Method.GET, uri)).flatMap(resp => resp.as[Json].map((resp.status, _)))

  private def ids(json: Json): List[String] =
    json.hcursor.downField("results").as[List[Json]].toOption.get.flatMap(_.hcursor.get[String]("business_id").toOption)

  private def near(query: String): Uri = Uri.unsafeFromString(s"/v1/search?lat=$Lat&lon=$Lon&$query")

  // ---------------------------------------------------------------- tests --

  test("text search finds businesses by name and category, nearest first") {
    search(near("q=pizza")).map { (status, json) =>
      assertEquals(status, Status.Ok)
      val found = ids(json)
      // Default radius 5km: NYC is out. Near beats far with the same rating.
      assertEquals(found.toSet, Set("it-pizza-near", "it-pizza-far", "it-pizza-closed"))
      assert(found.indexOf("it-pizza-near") < found.indexOf("it-pizza-far"), found)
      assertEquals(json.hcursor.get[Long]("total"), Right(3L))
      assertEquals(json.hcursor.get[Boolean]("total_is_exact"), Right(true))
    }
  }

  test("distance_m is the distance from the given point") {
    search(near("q=union+pizza")).map { (_, json) =>
      val hit = json.hcursor.downField("results").as[List[Json]].toOption.get
        .find(_.hcursor.get[String]("business_id") == Right("it-pizza-near")).get
      val d = hit.hcursor.get[Long]("distance_m").toOption.get
      assert(d >= 105 && d <= 118, s"distance_m=$d")
      assert(hit.hcursor.get[Double]("score").exists(_ > 0))
    }
  }

  test("open=true leaves out closed businesses") {
    search(near("q=pizza&open=true")).map((_, json) => assertEquals(ids(json).toSet, Set("it-pizza-near", "it-pizza-far")))
  }

  test("radius filters by distance") {
    search(near("q=pizza&radius=1km")).map((_, json) => assertEquals(ids(json).toSet, Set("it-pizza-near", "it-pizza-closed")))
  }

  test("without a location, there is no distance filter") {
    search(uri"/v1/search?q=pizza").map { (_, json) =>
      assert(ids(json).contains("it-sushi-ny"))
      assert(json.hcursor.downField("results").downN(0).downField("distance_m").failed)
    }
  }

  test("category matches exactly, any of several") {
    for
      (_, sushi)   <- search(uri"/v1/search?category=Sushi%20Bars")
      (_, either)  <- search(uri"/v1/search?category=Mexican&category=Coffee%20%26%20Tea")
      (_, lower)   <- search(uri"/v1/search?category=mexican")
    yield
      assertEquals(ids(sushi), List("it-sushi-ny"))
      assertEquals(ids(either).toSet, Set("it-tacos-good", "it-tacos-bad", "it-coffee"))
      assertEquals(ids(lower), Nil)
  }

  test("with equal text match and distance, the higher rating ranks first") {
    search(near("q=twin+tacos")).map((_, json) => assertEquals(ids(json).take(2), List("it-tacos-good", "it-tacos-bad")))
  }

  test("text in reviews is searchable") {
    search(near("q=carbonara")).map((_, json) => assertEquals(ids(json), List("it-hidden")))
  }

  test("accents and German spellings match the plain letters") {
    // döner, DÖNER, doner and doener all find "Berliner Döner"; "cafe" finds "café" in its review.
    val queries = List("q=d%C3%B6ner", "q=D%C3%96NER", "q=doner", "q=doener", "q=cafe", "q=caf%C3%A9")
    queries.traverse(q => search(near(q)).map((_, json) => q -> ids(json))).map { results =>
      results.foreach((q, found) => assertEquals(found, List("it-doner"), q))
    }
  }

  test("a typo still finds the business") {
    for
      (_, typo)  <- search(near("q=pizzza"))
      (_, typo2) <- search(near("q=tacoz"))
    yield
      assertEquals(ids(typo).toSet, Set("it-pizza-near", "it-pizza-far", "it-pizza-closed"))
      assertEquals(ids(typo2).toSet, Set("it-tacos-good", "it-tacos-bad"))
  }

  test("a correct spelling ranks above a near miss") {
    search(uri"/v1/search?q=pizza&lat=52.5219&lon=13.4132&radius=1km").map { (_, json) =>
      assertEquals(ids(json), List("it-berlin-pizza", "it-berlin-piazza"))
    }
  }

  test("the first letter must be right") {
    search(near("q=bizza")).map((_, json) => assertEquals(ids(json), Nil))
  }

  test("pages do not overlap and cover every match") {
    for
      (_, p1) <- search(near("size=3&page=1"))
      (_, p2) <- search(near("size=3&page=2"))
      (_, p3) <- search(near("size=3&page=3"))
    yield
      val all = ids(p1) ++ ids(p2) ++ ids(p3)
      assertEquals(ids(p1).size, 3)
      assertEquals(all.distinct.size, all.size)
      val farAway = Set("it-berlin-pizza", "it-berlin-piazza", "it-sushi-ny", "it-dateline-east", "it-dateline-west", "it-dateline-far", "it-pole-a", "it-pole-b")
      assertEquals(all.toSet, docs.map(_.hcursor.get[String]("business_id").toOption.get).toSet -- farAway)
      assertEquals(p2.hcursor.get[Int]("page"), Right(2))
  }

  test("invalid parameters are a 400 without querying OpenSearch") {
    search(uri"/v1/search?radius=2km&size=0").map { (status, json) =>
      assertEquals(status, Status.BadRequest)
      assertEquals(json.hcursor.downField("errors").as[List[Json]].map(_.size), Right(2))
    }
  }

  test("an index that does not exist yet gives an empty result") {
    search(uri"/v1/search?q=pizza", env().app(index = "businesses-missing")).map { (status, json) =>
      assertEquals(status, Status.Ok)
      assertEquals(json.hcursor.get[Long]("total"), Right(0L))
    }
  }

  test("an unreachable OpenSearch is a 503") {
    search(uri"/v1/search?q=pizza", env().app(uri = uri"http://127.0.0.1:1")).map { (status, json) =>
      assertEquals(status, Status.ServiceUnavailable)
      assertEquals(json.hcursor.get[String]("type"), Right("https://business-search/errors/search-unavailable"))
    }
  }

  // -------------------------------------------------------- sort=distance --

  private def distances(json: Json): List[Long] =
    json.hcursor.downField("results").as[List[Json]].toOption.get.flatMap(_.hcursor.get[Long]("distance_m").toOption)

  test("sort=distance returns nearest first, still with scores, ties broken by id") {
    search(near("sort=distance&radius=1km")).map { (status, json) =>
      assertEquals(status, Status.Ok)
      assertEquals(
        ids(json),
        List("it-coffee", "it-pizza-closed", "it-pizza-near", "it-tacos-bad", "it-tacos-good", "it-hidden")
      )
      val ds = distances(json)
      assertEquals(ds, ds.sorted)
      assert(json.hcursor.downField("results").as[List[Json]].toOption.get.forall(_.hcursor.get[Double]("score").exists(_ > 0)), json)
    }
  }

  test("sort=distance keeps the text match and filters; relevance can order the same hits differently") {
    for
      (_, byDistance)  <- search(near("q=pizza&sort=distance"))
      (_, byRelevance) <- search(near("q=pizza"))
    yield
      assertEquals(ids(byDistance), List("it-pizza-closed", "it-pizza-near", "it-pizza-far"))
      assertEquals(ids(byRelevance).toSet, ids(byDistance).toSet)
  }

  test("sort=distance pages do not overlap") {
    for
      (_, p1) <- search(near("sort=distance&size=2&page=1"))
      (_, p2) <- search(near("sort=distance&size=2&page=2"))
    yield
      assertEquals(ids(p1) ++ ids(p2), List("it-coffee", "it-pizza-closed", "it-pizza-near", "it-tacos-bad"))
  }

  test("sort=distance without a location is a 400") {
    search(uri"/v1/search?q=pizza&sort=distance").map { (status, json) =>
      assertEquals(status, Status.BadRequest)
      assertEquals(json.hcursor.downField("errors").downN(0).get[String]("field"), Right("sort"))
    }
  }

  // ----------------------------------------------------- edge geometry --

  test("a radius search finds businesses on both sides of the antimeridian, from either side") {
    for
      (_, fromEast) <- search(uri"/v1/search?lat=-16.8&lon=179.999&radius=2km&sort=distance")
      (_, fromWest) <- search(uri"/v1/search?lat=-16.8&lon=-179.999&radius=2km&sort=distance")
    yield
      // East is 0.004° away, west 0.009° across the line; the far one (10 km) is outside the radius.
      assertEquals(ids(fromEast), List("it-dateline-east", "it-dateline-west"))
      assertEquals(ids(fromWest), List("it-dateline-east", "it-dateline-west"))
      val List(east, west) = distances(fromEast): @unchecked
      assert(east >= 415 && east <= 435, s"east distance_m=$east")
      assert(west >= 945 && west <= 970, s"west distance_m=$west (would be ~38,000 km if measured the long way round)")
  }

  test("relevance ranking measures distance across the antimeridian") {
    // Same text match. West (5 stars) is 0.96 km away across the line, so it ranks first; measured
    // the long way round it would not even be inside the radius. East (3 stars, 0.4 km) beats
    // Far (5 stars, 10 km): the distance decay outweighs the better rating.
    search(uri"/v1/search?q=dateline&lat=-16.8&lon=179.999&radius=20km").map { (_, json) =>
      assertEquals(ids(json), List("it-dateline-west", "it-dateline-east", "it-dateline-far"))
    }
  }

  test("a radius search near the North Pole reaches across it") {
    search(uri"/v1/search?lat=89.99&lon=0&radius=3km&sort=distance").map { (_, json) =>
      assertEquals(ids(json), List("it-pole-a", "it-pole-b"))
      val List(a, b) = distances(json): @unchecked
      assertEquals(a, 0L)
      assert(b >= 2210 && b <= 2240, s"distance_m over the pole=$b")
    }
  }
