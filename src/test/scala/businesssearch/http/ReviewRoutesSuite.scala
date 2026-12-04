package businesssearch.http

import businesssearch.{InMemoryBusinessRepository, InMemoryReviewRepository}
import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.*
import org.http4s.headers.Location

class ReviewRoutesSuite extends CatsEffectSuite:

  private val business = Json.obj(
    "name"     -> Json.fromString("Osteria Example"),
    "location" -> Json.obj("lat" -> Json.fromInt(37), "lon" -> Json.fromInt(-122))
  )

  private def review(stars: Int, text: String = "Great pasta.") =
    Json.obj("stars" -> Json.fromInt(stars), "text" -> Json.fromString(text))

  /** An app with both route sets and one business, b-1, already stored. */
  private def withApp[A](f: HttpApp[IO] => IO[A]): IO[A] =
    for
      businesses <- InMemoryBusinessRepository.create
      reviews    <- InMemoryReviewRepository.create(businesses)
      app = (BusinessRoutes(businesses).routes <+> ReviewRoutes(reviews).routes).orNotFound
      _          <- app.run(Request[IO](Method.PUT, Uri.unsafeFromString("/v1/businesses/b-1")).withEntity(business))
      result     <- f(app)
    yield result

  private def asUser(user: Option[String], req: Request[IO]): Request[IO] =
    user.fold(req)(u => req.putHeaders(Header.Raw(ReviewRoutes.UserIdHeader, u)))

  private def put(user: String, body: Json, business: String = "b-1") =
    asUser(Some(user), Request[IO](Method.PUT, Uri.unsafeFromString(s"/v1/businesses/$business/review")).withEntity(body))

  private def getOwn(user: String, business: String = "b-1") =
    asUser(Some(user), Request[IO](Method.GET, Uri.unsafeFromString(s"/v1/businesses/$business/review")))

  private def delete(user: String, business: String = "b-1") =
    asUser(Some(user), Request[IO](Method.DELETE, Uri.unsafeFromString(s"/v1/businesses/$business/review")))

  private def list(query: String = "", business: String = "b-1") =
    Request[IO](Method.GET, Uri.unsafeFromString(s"/v1/businesses/$business/reviews$query"))

  private def run(app: HttpApp[IO], req: Request[IO]): IO[(Status, Json)] =
    // 204 has no body, so a body that is not JSON reads as null.
    app.run(req).flatMap(resp => resp.as[Json].handleError(_ => Json.Null).map(json => (resp.status, json)))

  /** (stars, review_count) of b-1, as the business endpoint reports them. */
  private def rating(app: HttpApp[IO]): IO[(Option[BigDecimal], Int)] =
    run(app, Request[IO](Method.GET, Uri.unsafeFromString("/v1/businesses/b-1"))).map { (_, json) =>
      (json.hcursor.get[Option[BigDecimal]]("stars").toOption.flatten, json.hcursor.get[Int]("review_count").getOrElse(-1))
    }

  private def errorFields(json: Json): List[String] =
    json.hcursor.downField("errors").as[List[Json]].getOrElse(Nil).flatMap(_.hcursor.get[String]("field").toOption)

  // ----------------------------------------------------------------- PUT --

  test("PUT creates the review: 201, Location, and the business rating counts it") {
    withApp { app =>
      for
        resp   <- app.run(put("u-1", review(4)))
        json   <- resp.as[Json]
        rating <- rating(app)
      yield
        assertEquals(resp.status, Status.Created)
        assertEquals(resp.headers.get[Location].map(_.uri.renderString), Some("/v1/businesses/b-1/review"))
        assertEquals(json.hcursor.get[String]("business_id"), Right("b-1"))
        assertEquals(json.hcursor.get[String]("user_id"), Right("u-1"))
        assertEquals(json.hcursor.get[Int]("stars"), Right(4))
        assertEquals(json.hcursor.get[String]("text"), Right("Great pasta."))
        assert(json.hcursor.get[String]("review_id").isRight)
        assertEquals(rating, (Some(BigDecimal("4.0")), 1))
    }
  }

  test("a second PUT by the same user edits the review: 200, same id, count unchanged, rating updated") {
    withApp { app =>
      for
        (_, first)       <- run(app, put("u-1", review(2, "Slow service.")))
        (status, edited) <- run(app, put("u-1", review(5, "Much better on my second visit.")))
        rating           <- rating(app)
      yield
        assertEquals(status, Status.Ok)
        assertEquals(edited.hcursor.get[String]("review_id"), first.hcursor.get[String]("review_id"))
        assertEquals(edited.hcursor.get[String]("created_at"), first.hcursor.get[String]("created_at"))
        assertNotEquals(edited.hcursor.get[String]("updated_at"), first.hcursor.get[String]("updated_at"))
        assertEquals(edited.hcursor.get[String]("text"), Right("Much better on my second visit."))
        assertEquals(rating, (Some(BigDecimal("5.0")), 1))
    }
  }

  test("an identical PUT is a no-op: 200 and updated_at not bumped") {
    withApp { app =>
      for
        (_, first)      <- run(app, put("u-1", review(4)))
        (status, again) <- run(app, put("u-1", review(4)))
      yield
        assertEquals(status, Status.Ok)
        assertEquals(again, first)
    }
  }

  test("reviews from different users are averaged, rounded to one decimal") {
    withApp { app =>
      for
        _      <- List("u-1" -> 5, "u-2" -> 4, "u-3" -> 4).traverse((u, s) => app.run(put(u, review(s))))
        rating <- rating(app)
      yield assertEquals(rating, (Some(BigDecimal("4.3")), 3))
    }
  }

  test("PUT for an unknown business is 404, and for an id that can never exist too") {
    withApp { app =>
      for
        (missing, problem) <- run(app, put("u-1", review(4), business = "b-404"))
        (invalid, _)       <- run(app, put("u-1", review(4), business = "not*valid"))
      yield
        assertEquals(missing, Status.NotFound)
        assertEquals(problem.hcursor.get[String]("title"), Right("Business not found"))
        assertEquals(invalid, Status.NotFound)
    }
  }

  test("PUT validates the body and reports every error") {
    val bad = Json.obj(
      "stars"     -> Json.fromDoubleOrNull(4.5),
      "text"      -> Json.fromInt(3),
      "user_id"   -> Json.fromString("someone-else"),
      "photo_url" -> Json.fromString("x")
    )
    withApp { app =>
      for (status, json) <- run(app, put("u-1", bad))
      yield
        assertEquals(status, Status.UnprocessableContent)
        assertEquals(errorFields(json).sorted, List("photo_url", "stars", "text", "user_id"))
    }
  }

  test("stars must be a whole number from 1 to 5 and is required") {
    withApp { app =>
      List(Json.fromInt(0), Json.fromInt(6), Json.fromString("5"), Json.Null).traverse { stars =>
        run(app, put("u-1", Json.obj("stars" -> stars))).map { (status, json) =>
          assertEquals(status, Status.UnprocessableContent, s"stars=$stars")
          assertEquals(errorFields(json), List("stars"))
        }
      }
    }
  }

  test("text is optional, trimmed, blank means none, and limited to 5000 characters (not UTF-16 units)") {
    withApp { app =>
      for
        (noText, a)   <- run(app, put("u-1", Json.obj("stars" -> Json.fromInt(3))))
        (blank, b)    <- run(app, put("u-2", review(3, "   ")))
        (atLimit, _)  <- run(app, put("u-3", review(3, "🍕" * 5000)))
        (tooLong, c)  <- run(app, put("u-4", review(3, "x" * 5001)))
      yield
        assertEquals((noText, blank, atLimit), (Status.Created, Status.Created, Status.Created))
        assertEquals(a.hcursor.downField("text").focus, Some(Json.Null))
        assertEquals(b.hcursor.downField("text").focus, Some(Json.Null))
        assertEquals((tooLong, errorFields(c)), (Status.UnprocessableContent, List("text")))
    }
  }

  test("PUT with a body that is not JSON is 400") {
    withApp { app =>
      val req = asUser(Some("u-1"), Request[IO](Method.PUT, Uri.unsafeFromString("/v1/businesses/b-1/review")).withEntity("{not json"))
      run(app, req).map((status, _) => assertEquals(status, Status.BadRequest))
    }
  }

  test("writes without a valid X-User-Id are 401") {
    withApp { app =>
      val base = Request[IO](Method.PUT, Uri.unsafeFromString("/v1/businesses/b-1/review")).withEntity(review(4))
      for
        (missing, problem) <- run(app, base)
        (invalid, _)       <- run(app, asUser(Some("not a valid id!"), base))
        (tooLong, _)       <- run(app, asUser(Some("u" * 23), base)) // user ids stay at 22, unlike business ids
        (deleted, _)       <- run(app, Request[IO](Method.DELETE, Uri.unsafeFromString("/v1/businesses/b-1/review")))
        rating             <- rating(app)
      yield
        assertEquals((missing, invalid, tooLong, deleted), (Status.Unauthorized, Status.Unauthorized, Status.Unauthorized, Status.Unauthorized))
        assertEquals(problem.hcursor.get[String]("type"), Right("https://business-search/errors/unauthenticated"))
        assertEquals(rating, (None, 0))
    }
  }

  // ----------------------------------------------------------- GET / DELETE --

  test("GET returns the caller's own review, and 404 when they have none") {
    withApp { app =>
      for
        _               <- app.run(put("u-1", review(4)))
        (own, json)     <- run(app, getOwn("u-1"))
        (other, _)      <- run(app, getOwn("u-2"))
      yield
        assertEquals(own, Status.Ok)
        assertEquals(json.hcursor.get[String]("user_id"), Right("u-1"))
        assertEquals(other, Status.NotFound)
    }
  }

  test("DELETE removes the review and the rating goes back; a second DELETE is 404") {
    withApp { app =>
      for
        _          <- app.run(put("u-1", review(5)))
        _          <- app.run(put("u-2", review(3)))
        (first, _) <- run(app, delete("u-1"))
        afterOne   <- rating(app)
        _          <- app.run(delete("u-2"))
        afterAll   <- rating(app)
        (again, _) <- run(app, delete("u-1"))
        (gone, _)  <- run(app, delete("u-1", business = "b-404"))
      yield
        assertEquals(first, Status.NoContent)
        assertEquals(afterOne, (Some(BigDecimal("3.0")), 1))
        assertEquals(afterAll, (None, 0))
        assertEquals(again, Status.NotFound)
        assertEquals(gone, Status.NotFound)
    }
  }

  test("a deleted review can be written again, as a new review") {
    withApp { app =>
      for
        _          <- app.run(put("u-1", review(5)))
        _          <- app.run(delete("u-1"))
        (status, _) <- run(app, put("u-1", review(2)))
        rating     <- rating(app)
      yield
        assertEquals(status, Status.Created)
        assertEquals(rating, (Some(BigDecimal("2.0")), 1))
    }
  }

  // ---------------------------------------------------------------- list --

  test("the list is paged, most recently updated first") {
    withApp { app =>
      for
        _              <- List("u-1", "u-2", "u-3").traverse(u => app.run(put(u, review(4))))
        _              <- app.run(put("u-1", review(2))) // edited last, so it comes first
        (status, page1) <- run(app, list("?size=2"))
        (_, page2)     <- run(app, list("?size=2&page=2"))
      yield
        def users(json: Json) = json.hcursor.downField("results").as[List[Json]].toOption.get.map(_.hcursor.get[String]("user_id").toOption.get)
        assertEquals(status, Status.Ok)
        assertEquals(page1.hcursor.get[Long]("total"), Right(3L))
        assertEquals((page1.hcursor.get[Int]("page"), page1.hcursor.get[Int]("size")), (Right(1), Right(2)))
        assertEquals(users(page1), List("u-1", "u-3"))
        assertEquals(users(page2), List("u-2"))
    }
  }

  test("the list needs no user, returns an empty page for a business without reviews, and 404 for an unknown one") {
    withApp { app =>
      for
        (status, json) <- run(app, list())
        (missing, _)   <- run(app, list(business = "b-404"))
      yield
        assertEquals(status, Status.Ok)
        assertEquals(json.hcursor.get[Long]("total"), Right(0L))
        assertEquals(json.hcursor.get[List[Json]]("results"), Right(Nil))
        assertEquals(missing, Status.NotFound)
    }
  }

  test("the list rejects bad paging and unknown parameters with 400") {
    withApp { app =>
      for (status, json) <- run(app, list("?page=0&size=51&sort=stars"))
      yield
        assertEquals(status, Status.BadRequest)
        assertEquals(errorFields(json).sorted, List("page", "size", "sort"))
    }
  }
