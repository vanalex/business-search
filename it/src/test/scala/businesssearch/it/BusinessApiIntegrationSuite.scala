package businesssearch.it

import businesssearch.config.DbConfig
import businesssearch.db.{Database, DoobieBusinessRepository}
import businesssearch.http.BusinessRoutes
import cats.effect.{IO, Resource}
import doobie.*
import doobie.implicits.*
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.*
import org.http4s.headers.Location
import org.http4s.implicits.*

import java.time.{Duration as JDuration, Instant}
import scala.concurrent.duration.*

/** Runs the real routes and repository in-process against MySQL in a container.
  *
  * One container is shared by the whole suite, so every test uses its own business ids
  * (prefix `it-`). Only the "keeps stars" test touches a seeded row (b-0001).
  */
class BusinessApiIntegrationSuite extends CatsEffectSuite:

  // Container start-up happens inside the fixture; give it time on a cold machine.
  override val munitIOTimeout: Duration = 3.minutes

  private final case class Env(xa: Transactor[IO], app: HttpApp[IO])

  private val env = ResourceSuiteLocalFixture(
    "mysql-app",
    for
      mysql <- MySqlContainer.resource
      xa    <- Database.transactor(DbConfig(mysql.getJdbcUrl, mysql.getUsername, mysql.getPassword, poolSize = 4))
    yield Env(xa, BusinessRoutes(DoobieBusinessRepository(xa)).routes.orNotFound)
  )

  override def munitFixtures = List(env)

  // ------------------------------------------------------------- helpers --

  private def body(name: String = "Osteria Example") = Json.obj(
    "name"        -> Json.fromString(name),
    "address"     -> Json.fromString("10 Demo Street"),
    "city"        -> Json.fromString("San Francisco"),
    "state"       -> Json.fromString("CA"),
    "postal_code" -> Json.fromString("94108"),
    "location"    -> Json.obj("lat" -> Json.fromDoubleOrNull(37.7879), "lon" -> Json.fromDoubleOrNull(-122.4074)),
    "categories"  -> Json.arr(Json.fromString("Restaurants"), Json.fromString("Italian")),
    "is_open"     -> Json.True
  )

  private def withId(id: String, json: Json): Json = json.deepMerge(Json.obj("business_id" -> Json.fromString(id)))

  private def put(id: String, json: Json): IO[(Status, Headers, Json)] =
    val req = Request[IO](Method.PUT, Uri.unsafeFromString(s"/v1/businesses/$id")).withEntity(json)
    env().app.run(req).flatMap(resp => resp.as[Json].map(j => (resp.status, resp.headers, j)))

  private def batch(items: Json*): IO[(Status, Json)] =
    val req = Request[IO](Method.POST, uri"/v1/businesses/batch").withEntity(Json.obj("items" -> Json.arr(items*)))
    env().app.run(req).flatMap(resp => resp.as[Json].map(j => (resp.status, j)))

  private def statuses(json: Json): List[(Option[String], String)] =
    json.hcursor.downField("results").as[List[Json]].toOption.get.map { r =>
      (r.hcursor.get[String]("business_id").toOption, r.hcursor.get[String]("status").toOption.get)
    }

  /** Row as MySQL stores it, read directly (not through the repository). */
  private final case class DbRow(
      name: String,
      address: Option[String],
      city: Option[String],
      categories: Option[String],
      isOpen: Boolean,
      stars: Option[BigDecimal],
      reviewCount: Int,
      updatedAtMillis: Long
  )

  private def row(id: String): IO[Option[DbRow]] =
    sql"""SELECT name, address, city, categories, is_open, stars, review_count,
                 CAST(UNIX_TIMESTAMP(updated_at) * 1000 AS SIGNED)
          FROM business WHERE business_id = $id"""
      .query[DbRow]
      .option
      .transact(env().xa)

  private def updatedAt(json: Json): Instant = Instant.parse(json.hcursor.get[String]("updated_at").toOption.get)

  private def get(id: String): IO[(Status, Json)] =
    val req = Request[IO](Method.GET, Uri.unsafeFromString(s"/v1/businesses/$id"))
    env().app.run(req).flatMap(resp => resp.as[Json].map(j => (resp.status, j)))

  // ----------------------------------------------------------------- GET --

  test("GET reads a seeded business from MySQL, including review-derived stars and review_count") {
    for
      (status, json) <- get("b-0001")
      stored         <- row("b-0001")
    yield
      assertEquals(status, Status.Ok)
      val db = stored.getOrElse(fail("seed row b-0001 is missing"))
      assertEquals(json.hcursor.get[String]("business_id"), Right("b-0001"))
      assertEquals(json.hcursor.get[String]("name"), Right(db.name))
      assertEquals(json.hcursor.get[Option[BigDecimal]]("stars"), Right(db.stars))
      assertEquals(json.hcursor.get[Int]("review_count"), Right(db.reviewCount))
      assertEquals(updatedAt(json).toEpochMilli, db.updatedAtMillis)
  }

  test("GET returns what PUT stored, and 404 for an id that does not exist") {
    for
      (_, _, putJson)     <- put("it-get", body())
      (status, getJson)   <- get("it-get")
      (missing, problem)  <- get("it-get-missing")
    yield
      assertEquals(status, Status.Ok)
      assertEquals(getJson, putJson)
      assertEquals(missing, Status.NotFound)
      assertEquals(problem.hcursor.get[Int]("status"), Right(404))
  }

  // ----------------------------------------------------------------- PUT --

  test("PUT creates the row in MySQL and returns 201 with the stored values") {
    for
      (status, headers, json) <- put("it-create", body())
      stored                  <- row("it-create")
    yield
      assertEquals(status, Status.Created)
      assertEquals(headers.get[Location].map(_.uri.renderString), Some("/v1/businesses/it-create"))
      val db = stored.getOrElse(fail("row was not written"))
      assertEquals(db.name, "Osteria Example")
      assertEquals(db.reviewCount, 0)
      assertEquals(db.stars, None)
      // updated_at in the response is exactly the database value, and it is "now" (no time-zone shift).
      assertEquals(updatedAt(json).toEpochMilli, db.updatedAtMillis)
      assert(JDuration.between(updatedAt(json), Instant.now()).abs.toMinutes < 2, s"updated_at=${updatedAt(json)}")
  }

  test("a 64-character id and source / source_id are stored in MySQL and read back") {
    val id       = "it-" + "o" * 61
    val sourceId = "6c1b2f8e-3f0a-4d43-9d3e-5a7c1e2b9f40"
    val imported = body().deepMerge(Json.obj("source" -> Json.fromString("overture"), "source_id" -> Json.fromString(sourceId)))
    for
      (status, _, _)   <- put(id, imported)
      (_, getJson)     <- get(id)
      stored           <- sql"SELECT source, source_id FROM business WHERE business_id = $id"
                            .query[(Option[String], Option[String])].option.transact(env().xa)
      (cleared, _, _)  <- put(id, body())
      afterClear       <- sql"SELECT source, source_id FROM business WHERE business_id = $id"
                            .query[(Option[String], Option[String])].option.transact(env().xa)
    yield
      assertEquals(status, Status.Created)
      assertEquals(id.length, 64)
      assertEquals(getJson.hcursor.get[String]("business_id"), Right(id))
      assertEquals(getJson.hcursor.get[String]("source"), Right("overture"))
      assertEquals(getJson.hcursor.get[String]("source_id"), Right(sourceId))
      assertEquals(stored, Some((Some("overture"), Some(sourceId))))
      // PUT replaces the whole resource, so leaving the source out clears it.
      assertEquals(cleared, Status.Ok)
      assertEquals(afterClear, Some((None, None)))
  }

  test("PUT with an identical body is a no-op: 200, unchanged, updated_at not bumped") {
    for
      (_, _, first)      <- put("it-same", body())
      _                  <- IO.sleep(20.millis) // make a bumped TIMESTAMP(3) observable
      (status, _, again) <- put("it-same", body())
      (_, batchJson)     <- batch(withId("it-same", body()))
    yield
      assertEquals(status, Status.Ok)
      assertEquals(updatedAt(again), updatedAt(first))
      assertEquals(statuses(batchJson), List(Some("it-same") -> "unchanged"))
  }

  test("PUT on a seeded business keeps the review-derived stars and review_count") {
    for
      before          <- row("b-0001")
      (status, _, js) <- put("b-0001", body(name = "Trattoria Demo"))
      after           <- row("b-0001")
    yield
      assertEquals(before.map(r => (r.stars, r.reviewCount)), Some((Some(BigDecimal("4.5")), 2)))
      assertEquals(status, Status.Ok)
      assertEquals(after.map(r => (r.stars, r.reviewCount)), Some((Some(BigDecimal("4.5")), 2)))
      assertEquals(js.hcursor.get[BigDecimal]("stars"), Right(BigDecimal("4.5")))
      assertEquals(js.hcursor.get[Int]("review_count"), Right(2))
  }

  test("PUT replaces the whole resource: omitted optional fields become NULL") {
    val minimal = Json.obj(
      "name"     -> Json.fromString("Bare Minimum"),
      "location" -> Json.obj("lat" -> Json.fromInt(1), "lon" -> Json.fromInt(2))
    )
    for
      _      <- put("it-replace", body().deepMerge(Json.obj("is_open" -> Json.False)))
      _      <- put("it-replace", minimal)
      stored <- row("it-replace")
    yield
      val db = stored.get
      assertEquals(db.name, "Bare Minimum")
      assertEquals((db.address, db.city, db.categories), (None, None, None))
      assertEquals(db.isOpen, true) // is_open defaults to true when omitted
  }

  test("names at the length limit with multi-byte characters are stored intact; one more is rejected") {
    // 145 two-byte chars + 55 four-byte emoji = 255 UTF-16 code units, 200 code points.
    val atLimit  = "é" * 145 + "🍕" * 55
    val tooLong  = atLimit + "x"
    for
      (created, _, _) <- put("it-utf8", body(name = atLimit))
      stored          <- row("it-utf8")
      (rejected, _, problem) <- put("it-utf8-long", body(name = tooLong))
      missing         <- row("it-utf8-long")
    yield
      assertEquals(created, Status.Created)
      assertEquals(stored.map(_.name), Some(atLimit))
      assertEquals(rejected, Status.UnprocessableContent)
      assertEquals(problem.hcursor.downField("errors").downArray.get[String]("field"), Right("name"))
      assertEquals(missing, None)
  }

  test("categories round-trip: stored as a comma list, returned as a de-duplicated array in order") {
    val cats = Json.arr(List("Coffee & Tea", " Bakeries ", "Coffee & Tea").map(Json.fromString)*)
    for
      (_, _, json) <- put("it-cats", body().deepMerge(Json.obj("categories" -> cats)))
      stored       <- row("it-cats")
    yield
      assertEquals(stored.flatMap(_.categories), Some("Coffee & Tea, Bakeries"))
      assertEquals(json.hcursor.get[List[String]]("categories"), Right(List("Coffee & Tea", "Bakeries")))
  }

  // --------------------------------------------------------------- batch --

  test("batch statuses match what MySQL actually did") {
    for
      _              <- put("it-b-existing", body(name = "Old Name"))
      _              <- put("it-b-same", body())
      (status, json) <- batch(
                          withId("it-b-new", body()),
                          withId("it-b-existing", body(name = "New Name")),
                          withId("it-b-same", body()),
                          withId("it-b-bad", body(name = ""))
                        )
      created        <- row("it-b-new")
      updated        <- row("it-b-existing")
      rejected       <- row("it-b-bad")
    yield
      assertEquals(status, Status.Ok)
      assertEquals(
        statuses(json),
        List(
          Some("it-b-new")      -> "created",
          Some("it-b-existing") -> "updated",
          Some("it-b-same")     -> "unchanged",
          Some("it-b-bad")      -> "rejected"
        )
      )
      assertEquals(json.hcursor.get[Int]("accepted"), Right(3))
      assertEquals(json.hcursor.get[Int]("rejected"), Right(1))
      assert(created.isDefined)
      assertEquals(updated.map(_.name), Some("New Name"))
      assertEquals(rejected, None)
  }

  test("batch is one transaction: a database failure on one item leaves no rows from the batch") {
    // A trigger makes MySQL reject one specific id, simulating a failure that validation cannot catch.
    val installTrigger =
      sql"""CREATE TRIGGER it_fail_on_boom BEFORE INSERT ON business FOR EACH ROW
            BEGIN
              IF NEW.business_id = 'it-tx-boom' THEN
                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'forced failure for integration test';
              END IF;
            END""".update.run.transact(env().xa)
    val dropTrigger = sql"DROP TRIGGER IF EXISTS it_fail_on_boom".update.run.transact(env().xa).void

    Resource.make(installTrigger)(_ => dropTrigger).use { _ =>
      for
        result <- batch(withId("it-tx-1", body()), withId("it-tx-boom", body()), withId("it-tx-2", body())).attempt
        first  <- row("it-tx-1")
        last   <- row("it-tx-2")
      yield
        assert(result.isLeft, s"expected the batch to fail, got $result")
        assertEquals(first, None, "it-tx-1 was written before the failure and must have been rolled back")
        assertEquals(last, None)
    }
  }
