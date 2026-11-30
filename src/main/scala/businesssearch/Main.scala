package businesssearch

import businesssearch.config.AppConfig
import businesssearch.db.{Database, DoobieBusinessRepository, DoobieReviewRepository}
import businesssearch.http.{BusinessRoutes, ReviewRoutes, SearchRoutes}
import businesssearch.search.OpenSearchRepository
import cats.effect.{IO, IOApp, Resource}
import cats.syntax.all.*
import com.comcast.ip4s.*
import org.http4s.Uri
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.middleware.Logger

object Main extends IOApp.Simple:
  def run: IO[Unit] =
    val config = AppConfig.fromEnv()
    val server = for
      port      <- Resource.eval(IO.fromOption(Port.fromInt(config.httpPort))(new IllegalArgumentException(s"invalid HTTP_PORT ${config.httpPort}")))
      searchUri <- Resource.eval(IO.fromEither(Uri.fromString(config.openSearch.url).leftMap(e => new IllegalArgumentException(s"invalid OPENSEARCH_URL: ${e.message}"))))
      xa        <- Database.transactor(config.db)
      client    <- EmberClientBuilder.default[IO].withTimeout(config.openSearch.requestTimeout).build
      routes = BusinessRoutes(DoobieBusinessRepository(xa)).routes <+>
        ReviewRoutes(DoobieReviewRepository(xa)).routes <+>
        SearchRoutes(OpenSearchRepository(client, searchUri, config.openSearch)).routes
      app = Logger.httpApp(logHeaders = false, logBody = false)(routes.orNotFound)
      server <- EmberServerBuilder.default[IO].withHost(ipv4"0.0.0.0").withPort(port).withHttpApp(app).build
    yield server
    server.useForever
