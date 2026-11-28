package businesssearch

import businesssearch.config.AppConfig
import businesssearch.db.{Database, DoobieBusinessRepository}
import businesssearch.http.BusinessRoutes
import cats.effect.{IO, IOApp}
import com.comcast.ip4s.*
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.middleware.Logger

object Main extends IOApp.Simple:
  def run: IO[Unit] =
    val config = AppConfig.fromEnv()
    val server = for
      xa <- Database.transactor(config.db)
      routes = BusinessRoutes(DoobieBusinessRepository(xa)).routes
      app    = Logger.httpApp(logHeaders = false, logBody = false)(routes.orNotFound)
      port  <- cats.effect.Resource.eval(IO.fromOption(Port.fromInt(config.httpPort))(new IllegalArgumentException(s"invalid HTTP_PORT ${config.httpPort}")))
      server <- EmberServerBuilder.default[IO].withHost(ipv4"0.0.0.0").withPort(port).withHttpApp(app).build
    yield server
    server.useForever
