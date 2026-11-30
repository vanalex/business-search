package businesssearch.http

import businesssearch.InMemoryBusinessRepository
import cats.effect.IO
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.*
import org.http4s.headers.Location
import org.http4s.implicits.*

class BusinessRoutesSuite extends CatsEffectSuite:

  private val valid = Json.obj(
    "name"        -> Json.fromString("Osteria Example"),
    "address"     -> Json.fromString("10 Demo Street"),
    "city"        -> Json.fromString("San Francisco"),
    "state"       -> Json.fromString("CA"),
    "postal_code" -> Json.fromString("94108"),
    "location"    -> Json.obj("lat" -> Json.fromDouble(37.7879).get, "lon" -> Json.fromDouble(-122.4074).get),
    "categories"  -> Json.arr(Json.fromString("Restaurants"), Json.fromString("Italian")),
    "is_open"     -> Json.True
  )

  private def withRoutes[A](f: (HttpApp[IO], InMemoryBusinessRepository) => IO[A]): IO[A] =
    InMemoryBusinessRepository.create.flatMap(repo => f(BusinessRoutes(repo).routes.orNotFound, repo))

  private def put(id: String, body: Json) =
    Request[IO](Method.PUT, Uri.unsafeFromString(s"/v1/businesses/$id")).withEntity(body)

  private def batch(body: Json) =
    Request[IO](Method.POST, uri"/v1/businesses/batch").withEntity(body)

  private def errorFields(json: Json): List[String] =
    json.hcursor.downField("errors").as[List[Json]].getOrElse(Nil).flatMap(_.hcursor.get[String]("field").toOption)

  // ------------------------------------------------------------------ GET --

  private def get(id: String) =
    Request[IO](Method.GET, Uri.unsafeFromString(s"/v1/businesses/$id"))

  test("GET returns 200 with the stored business") {
    withRoutes { (app, _) =>
      for
        _    <- app.run(put("b-0100", valid))
        resp <- app.run(get("b-0100"))
        body <- resp.as[Json]
      yield
        assertEquals(resp.status, Status.Ok)
        assertEquals(body.hcursor.get[String]("business_id"), Right("b-0100"))
        assertEquals(body.hcursor.get[String]("name"), Right("Osteria Example"))
        assertEquals(body.hcursor.get[List[String]]("categories"), Right(List("Restaurants", "Italian")))
        assertEquals(body.hcursor.get[Int]("review_count"), Right(0))
    }
  }

  test("GET returns the same body as the PUT that stored it") {
    withRoutes { (app, _) =>
      for
        putBody <- app.run(put("b-0100", valid)).flatMap(_.as[Json])
        getBody <- app.run(get("b-0100")).flatMap(_.as[Json])
      yield assertEquals(getBody, putBody)
    }
  }

  test("GET for an unknown id returns 404 as a problem document") {
    withRoutes { (app, _) =>
      for
        resp <- app.run(get("b-9999"))
        body <- resp.as[Json]
      yield
        assertEquals(resp.status, Status.NotFound)
        assertEquals(resp.contentType.map(ct => s"${ct.mediaType.mainType}/${ct.mediaType.subType}"), Some("application/problem+json"))
        assertEquals(body.hcursor.get[Int]("status"), Right(404))
        assertEquals(body.hcursor.get[String]("type"), Right("https://business-search/errors/not-found"))
    }
  }

  test("GET for an id that can never exist returns 404") {
    withRoutes { (app, _) =>
      for
        tooLong <- app.run(get("x" * 23))
        badChar <- app.run(get("b%200001"))
      yield
        assertEquals(tooLong.status, Status.NotFound)
        assertEquals(badChar.status, Status.NotFound)
    }
  }

  // ------------------------------------------------------------------ PUT --

  test("PUT creates a new business and returns 201 with the stored row") {
    withRoutes { (app, repo) =>
      for
        resp   <- app.run(put("b-0100", valid))
        body   <- resp.as[Json]
        stored <- repo.get("b-0100")
      yield
        assertEquals(resp.status, Status.Created)
        assertEquals(resp.headers.get[Location].map(_.uri.renderString), Some("/v1/businesses/b-0100"))
        assertEquals(body.hcursor.get[String]("business_id"), Right("b-0100"))
        assertEquals(body.hcursor.get[Int]("review_count"), Right(0))
        assert(body.hcursor.downField("stars").focus.exists(_.isNull))
        assertEquals(body.hcursor.get[List[String]]("categories"), Right(List("Restaurants", "Italian")))
        assert(stored.isDefined)
    }
  }

  test("PUT on an existing business returns 200, and status reflects updated values") {
    withRoutes { (app, repo) =>
      for
        _      <- app.run(put("b-0100", valid))
        again  <- app.run(put("b-0100", valid))
        update <- app.run(put("b-0100", valid.deepMerge(Json.obj("is_open" -> Json.False))))
        stored <- repo.get("b-0100")
      yield
        assertEquals(again.status, Status.Ok)
        assertEquals(update.status, Status.Ok)
        assertEquals(stored.map(_.isOpen), Some(false))
    }
  }

  test("PUT rejects read-only and unknown fields") {
    withRoutes { (app, _) =>
      val body = valid.deepMerge(Json.obj("stars" -> Json.fromInt(5), "review_count" -> Json.fromInt(999), "colour" -> Json.fromString("red")))
      for
        resp <- app.run(put("b-0100", body))
        json <- resp.as[Json]
      yield
        assertEquals(resp.status, Status.UnprocessableContent)
        assertEquals(resp.contentType.map(ct => s"${ct.mediaType.mainType}/${ct.mediaType.subType}"), Some("application/problem+json"))
        assertEquals(errorFields(json).toSet, Set("stars", "review_count", "colour"))
    }
  }

  test("PUT reports every validation error at once") {
    withRoutes { (app, _) =>
      val body = Json.obj(
        "name"       -> Json.fromString("   "),
        "state"      -> Json.fromString("California!"),
        "location"   -> Json.obj("lat" -> Json.fromInt(123), "lon" -> Json.fromString("west")),
        "categories" -> Json.arr(Json.fromString("Coffee, Tea")),
        "is_open"    -> Json.fromString("yes")
      )
      for
        resp <- app.run(put("b-0100", body))
        json <- resp.as[Json]
      yield
        assertEquals(resp.status, Status.UnprocessableContent)
        assertEquals(
          errorFields(json).toSet,
          Set("name", "state", "location.lat", "location.lon", "categories[0]", "is_open")
        )
    }
  }

  test("PUT rejects a body id that differs from the URL id, and invalid URL ids") {
    withRoutes { (app, _) =>
      for
        mismatch <- app.run(put("b-0100", valid.deepMerge(Json.obj("business_id" -> Json.fromString("b-0200")))))
        badId    <- app.run(put("this-id-is-far-too-long-for-the-column", valid))
      yield
        assertEquals(mismatch.status, Status.UnprocessableContent)
        assertEquals(badId.status, Status.UnprocessableContent)
    }
  }

  test("PUT answers 400 for malformed JSON") {
    withRoutes { (app, _) =>
      val req = Request[IO](Method.PUT, uri"/v1/businesses/b-0100").withEntity("{not json")
      app.run(req).map(resp => assertEquals(resp.status, Status.BadRequest))
    }
  }

  // ---------------------------------------------------------------- batch --

  test("batch upserts valid items and reports rejected ones in order") {
    withRoutes { (app, repo) =>
      val items = Json.arr(
        valid.deepMerge(Json.obj("business_id" -> Json.fromString("b-1"))),
        valid.deepMerge(Json.obj("business_id" -> Json.fromString("b-2"), "name" -> Json.fromString(""))),
        valid.deepMerge(Json.obj("business_id" -> Json.fromString("b-1"))),
        valid.deepMerge(Json.obj("business_id" -> Json.fromString("b-3")))
      )
      for
        resp <- app.run(batch(Json.obj("items" -> items)))
        json <- resp.as[Json]
        b1   <- repo.get("b-1")
        b2   <- repo.get("b-2")
      yield
        assertEquals(resp.status, Status.Ok)
        assertEquals(json.hcursor.get[Int]("accepted"), Right(2))
        assertEquals(json.hcursor.get[Int]("rejected"), Right(2))
        val statuses = json.hcursor.downField("results").as[List[Json]].toOption.get.map(r =>
          (r.hcursor.get[String]("business_id").toOption, r.hcursor.get[String]("status").toOption.get)
        )
        assertEquals(
          statuses,
          List(Some("b-1") -> "created", Some("b-2") -> "rejected", Some("b-1") -> "rejected", Some("b-3") -> "created")
        )
        assert(b1.isDefined)
        assert(b2.isEmpty)
    }
  }

  test("batch requires business_id on every item") {
    withRoutes { (app, _) =>
      for
        resp <- app.run(batch(Json.obj("items" -> Json.arr(valid))))
        json <- resp.as[Json]
      yield
        assertEquals(json.hcursor.get[Int]("rejected"), Right(1))
        val fields = json.hcursor.downField("results").downArray.downField("errors").as[List[Json]].toOption.get
          .flatMap(_.hcursor.get[String]("field").toOption)
        assertEquals(fields, List("business_id"))
    }
  }

  test("batch rejects a missing, empty or oversized items array") {
    withRoutes { (app, _) =>
      val tooMany = Json.arr(List.fill(BusinessRoutes.MaxBatchSize + 1)(valid)*)
      for
        missing <- app.run(batch(Json.obj()))
        empty   <- app.run(batch(Json.obj("items" -> Json.arr())))
        big     <- app.run(batch(Json.obj("items" -> tooMany)))
      yield
        assertEquals(missing.status, Status.UnprocessableContent)
        assertEquals(empty.status, Status.UnprocessableContent)
        assertEquals(big.status, Status.PayloadTooLarge)
    }
  }
