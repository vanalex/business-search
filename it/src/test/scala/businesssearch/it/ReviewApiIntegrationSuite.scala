package businesssearch.it

import businesssearch.config.DbConfig
import businesssearch.db.{Database, DoobieBusinessRepository, DoobieReviewRepository}
import businesssearch.http.{BusinessRoutes, ReviewRoutes}
import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.*

import java.time.{Duration as JDuration, Instant}
import scala.concurrent.duration.*

/** The review routes and repository against MySQL in a container.
  *
  * Every test creates its own business (prefix `it-r-`), so tests don't share ratings.
  */
class ReviewApiIntegrationSuite extends CatsEffectSuite:

  override val munitIOTimeout: Duration = 3.minutes

  private final case class Env(xa: Transactor[IO], app: HttpApp[IO])

  private val env = ResourceSuiteLocalFixture(
    "mysql-app",
    for
      mysql <- MySqlContainer.resource
      // A pool large enough for the concurrency tests to really run in parallel.
      xa    <- Database.transactor(DbConfig(mysql.getJdbcUrl, mysql.getUsername, mysql.getPassword, poolSize = 12))
    yield Env(xa, (BusinessRoutes(DoobieBusinessRepository(xa)).routes <+> ReviewRoutes(DoobieReviewRepository(xa)).routes).orNotFound)
  )

  override def munitFixtures = List(env)

  // ------------------------------------------------------------- helpers --

  private def call(req: Request[IO]): IO[(Status, Json)] =
    env().app.run(req).flatMap(resp => resp.as[Json].handleError(_ => Json.Null).map(json => (resp.status, json)))

  private def createBusiness(id: String): IO[Unit] =
    val body = Json.obj("name" -> Json.fromString(s"Business $id"), "location" -> Json.obj("lat" -> Json.fromInt(1), "lon" -> Json.fromInt(2)))
    call(Request[IO](Method.PUT, Uri.unsafeFromString(s"/v1/businesses/$id")).withEntity(body))
      .map((status, _) => assertEquals(status, Status.Created))

  private def withUser(user: String, req: Request[IO]) = req.putHeaders(Header.Raw(ReviewRoutes.UserIdHeader, user))

  private def put(business: String, user: String, stars: Int, text: String = "Nice place."): IO[(Status, Json)] =
    val body = Json.obj("stars" -> Json.fromInt(stars), "text" -> Json.fromString(text))
    call(withUser(user, Request[IO](Method.PUT, Uri.unsafeFromString(s"/v1/businesses/$business/review")).withEntity(body)))

  private def delete(business: String, user: String): IO[(Status, Json)] =
    call(withUser(user, Request[IO](Method.DELETE, Uri.unsafeFromString(s"/v1/businesses/$business/review"))))

  private def list(business: String, query: String = ""): IO[(Status, Json)] =
    call(Request[IO](Method.GET, Uri.unsafeFromString(s"/v1/businesses/$business/reviews$query")))

  /** (stars, review_count, updated_at millis) of the business, read directly from MySQL. */
  private def rating(id: String): IO[(Option[BigDecimal], Int, Long)] =
    sql"""SELECT stars, review_count, CAST(UNIX_TIMESTAMP(updated_at) * 1000 AS SIGNED)
          FROM business WHERE business_id = $id"""
      .query[(Option[BigDecimal], Int, Long)]
      .unique
      .transact(env().xa)

  private def reviewRows(business: String): IO[List[(String, Int, Option[String])]] =
    sql"SELECT user_id, stars, text FROM review WHERE business_id = $business ORDER BY user_id"
      .query[(String, Int, Option[String])]
      .to[List]
      .transact(env().xa)

  private def instant(json: Json, field: String): Instant = Instant.parse(json.hcursor.get[String](field).toOption.get)

  // --------------------------------------------------------------- tests --

  test("create, edit and delete keep stars and review_count in MySQL in step with the reviews") {
    val b = "it-r-lifecycle"
    for
      _              <- createBusiness(b)
      (created, _)   <- put(b, "u-1", 5)
      afterCreate    <- rating(b)
      _              <- put(b, "u-2", 2)
      afterSecond    <- rating(b)
      (edited, _)    <- put(b, "u-2", 4)
      afterEdit      <- rating(b)
      (deleted, _)   <- delete(b, "u-1")
      afterDelete    <- rating(b)
      _              <- delete(b, "u-2")
      afterAll       <- rating(b)
    yield
      assertEquals((created, edited, deleted), (Status.Created, Status.Ok, Status.NoContent))
      assertEquals((afterCreate._1, afterCreate._2), (Some(BigDecimal("5.0")), 1))
      assertEquals((afterSecond._1, afterSecond._2), (Some(BigDecimal("3.5")), 2))
      assertEquals((afterEdit._1, afterEdit._2), (Some(BigDecimal("4.5")), 2))
      assertEquals((afterDelete._1, afterDelete._2), (Some(BigDecimal("4.0")), 1))
      assertEquals((afterAll._1, afterAll._2), (None, 0))
  }

  test("an edit keeps review_id and created_at, bumps updated_at, and stores one row") {
    val b = "it-r-edit"
    for
      _                <- createBusiness(b)
      (_, first)       <- put(b, "u-1", 3, "Okay.")
      _                <- IO.sleep(20.millis)
      (_, edited)      <- put(b, "u-1", 4, "Better the second time.")
      rows             <- reviewRows(b)
    yield
      assertEquals(edited.hcursor.get[String]("review_id"), first.hcursor.get[String]("review_id"))
      assertEquals(edited.hcursor.get[String]("review_id").map(_.length), Right(22))
      assertEquals(instant(edited, "created_at"), instant(first, "created_at"))
      assert(instant(edited, "updated_at").isAfter(instant(first, "updated_at")))
      // created_at is stored as UTC: it must be "now", not shifted by a time zone.
      assert(JDuration.between(instant(first, "created_at"), Instant.now()).abs.toMinutes < 2, s"created_at=${instant(first, "created_at")}")
      assertEquals(rows, List(("u-1", 4, Some("Better the second time."))))
  }

  test("a text-only edit bumps the business updated_at (so CDC emits it); an identical PUT bumps nothing") {
    val b = "it-r-touch"
    for
      _           <- createBusiness(b)
      _           <- put(b, "u-1", 4, "First words.")
      before      <- rating(b)
      _           <- IO.sleep(20.millis)
      _           <- put(b, "u-1", 4, "Second words.")
      afterText   <- rating(b)
      _           <- IO.sleep(20.millis)
      (same, _)   <- put(b, "u-1", 4, "Second words.")
      afterSame   <- rating(b)
    yield
      assert(afterText._3 > before._3, s"business updated_at not bumped: ${before._3} -> ${afterText._3}")
      assertEquals(same, Status.Ok)
      assertEquals(afterSame, afterText)
  }

  test("the unique key allows only one review per user and business") {
    val b = "it-r-unique"
    val duplicate =
      sql"""INSERT INTO review (review_id, business_id, user_id, stars, created_at)
            VALUES ('it-dup-2', $b, 'u-1', 3, UTC_TIMESTAMP())""".update.run.transact(env().xa).attempt
    for
      _      <- createBusiness(b)
      _      <- put(b, "u-1", 5)
      result <- duplicate
    yield assert(result.left.exists(_.getMessage.contains("uq_review_business_user")), s"expected a duplicate-key error, got $result")
  }

  test("concurrent PUTs by the same user end with one review and review_count 1") {
    val b = "it-r-race-same"
    for
      _        <- createBusiness(b)
      statuses <- (1 to 10).toList.parTraverse(i => put(b, "u-1", (i % 5) + 1, s"Visit $i").map(_._1))
      rows     <- reviewRows(b)
      (stars, count, _) <- rating(b)
    yield
      assertEquals(statuses.count(_ == Status.Created), 1, statuses.toString)
      assertEquals(rows.size, 1)
      assertEquals(count, 1)
      assertEquals(stars, Some(BigDecimal(rows.head._2).setScale(1)))
  }

  test("concurrent reviews by different users are all counted in the business rating") {
    val b     = "it-r-race-many"
    val users = (1 to 20).toList.map(i => s"u-$i" -> ((i % 5) + 1))
    for
      _        <- createBusiness(b)
      statuses <- users.parTraverse((u, s) => put(b, u, s).map(_._1))
      (stars, count, _) <- rating(b)
    yield
      assertEquals(statuses.distinct, List(Status.Created))
      assertEquals(count, 20)
      // 4 of each of 1-5 stars -> exactly 3.0
      assertEquals(stars, Some(BigDecimal("3.0")))
  }

  test("reviews of an unknown business are 404 and nothing is written") {
    for
      (status, _) <- put("it-r-missing", "u-1", 5)
      (listed, _) <- list("it-r-missing")
      (gone, _)   <- delete("it-r-missing", "u-1")
      rows        <- reviewRows("it-r-missing")
    yield
      assertEquals((status, listed, gone), (Status.NotFound, Status.NotFound, Status.NotFound))
      assertEquals(rows, Nil)
  }

  test("the list pages the seeded reviews of b-0001, most recently updated first") {
    for
      (status, page1) <- list("b-0001", "?size=1")
      (_, page2)      <- list("b-0001", "?size=1&page=2")
      (_, page3)      <- list("b-0001", "?size=1&page=3")
    yield
      def ids(json: Json) = json.hcursor.downField("results").as[List[Json]].toOption.get.map(_.hcursor.get[String]("review_id").toOption.get)
      assertEquals(status, Status.Ok)
      assertEquals(page1.hcursor.get[Long]("total"), Right(2L))
      assertEquals((ids(page1) ++ ids(page2)).sorted, List("r-0001", "r-0002"))
      assertEquals(ids(page3), Nil)
  }
