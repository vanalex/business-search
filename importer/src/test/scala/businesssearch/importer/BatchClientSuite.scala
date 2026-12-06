package businesssearch.importer

import com.sun.net.httpserver.HttpServer

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

class BatchClientSuite extends munit.FunSuite {
  /** Answers every request with `status` and `body`, and records the last request body. */
  private def withServer[A](status: Int, body: String)(f: (String, AtomicReference[String]) => A): A = {
    val seen   = new AtomicReference[String]()
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/v1/businesses", ex => {
      seen.set(new String(ex.getRequestBody.readAllBytes(), StandardCharsets.UTF_8))
      val bytes = body.getBytes(StandardCharsets.UTF_8)
      ex.sendResponseHeaders(status, bytes.length.toLong)
      ex.getResponseBody.write(bytes)
      ex.close()
    })
    server.start()
    try f(s"http://127.0.0.1:${server.getAddress.getPort}", seen)
    finally server.stop(0)
  }

  test("sends the items as one batch and counts the per-item statuses") {
    val answer =
      """{"accepted":3,"rejected":1,"results":[
        |{"business_id":"a","status":"created"},{"business_id":"b","status":"updated"},
        |{"business_id":"c","status":"unchanged"},{"business_id":"d","status":"rejected","errors":[{"field":"name","message":"is required"}]}]}""".stripMargin
    withServer(200, answer) { (url, seen) =>
      val counts = new BatchClient(url).send(Seq("""{"business_id":"a"}""", """{"business_id":"b"}"""))
      assertEquals(counts, BatchClient.Counts(1, 1, 1, 1))
      assertEquals(seen.get(), """{"items":[{"business_id":"a"},{"business_id":"b"}]}""")
    }
  }

  test("a non-200 answer stops the import") {
    withServer(413, """{"title":"Batch too large"}""") { (url, _) =>
      val e = intercept[IllegalStateException](new BatchClient(url).send(Seq("{}")))
      assert(e.getMessage.contains("413"), e.getMessage)
    }
  }

  test("checkReachable passes when the API answers 404 for the probe id, or 200") {
    withServer(404, """{"title":"Business not found"}""")((url, _) => new BatchClient(url).checkReachable())
    withServer(200, "{}")((url, _) => new BatchClient(url).checkReachable())
  }

  test("checkReachable fails with a clear message when nothing listens on the port") {
    val port = { val s = new java.net.ServerSocket(0); try s.getLocalPort finally s.close() }
    val e    = intercept[BatchClient.ApiUnavailable](new BatchClient(s"http://127.0.0.1:$port").checkReachable())
    assert(e.getMessage.contains(s"API not reachable at http://127.0.0.1:$port") && e.getMessage.contains("sbt run"), e.getMessage)
  }

  test("checkReachable fails when the API answers with a server error, e.g. MySQL down") {
    withServer(500, """{"title":"Internal error"}""") { (url, _) =>
      val e = intercept[BatchClient.ApiUnavailable](new BatchClient(url).checkReachable())
      assert(e.getMessage.contains("answered 500"), e.getMessage)
    }
  }

  test("send also reports an API that went away with a clear message") {
    val port = { val s = new java.net.ServerSocket(0); try s.getLocalPort finally s.close() }
    val e    = intercept[BatchClient.ApiUnavailable](new BatchClient(s"http://127.0.0.1:$port").send(Seq("{}")))
    assert(e.getMessage.contains("API not reachable"), e.getMessage)
  }
}
