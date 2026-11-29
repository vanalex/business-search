package businesssearch.config

import scala.concurrent.duration.*

final case class DbConfig(url: String, user: String, password: String, poolSize: Int)

/** @param queryTimeout   sent to OpenSearch as the search `timeout`
  * @param requestTimeout the HTTP call gives up after this, whatever OpenSearch does
  */
final case class OpenSearchConfig(url: String, index: String, queryTimeout: FiniteDuration, requestTimeout: FiniteDuration)

final case class AppConfig(httpPort: Int, db: DbConfig, openSearch: OpenSearchConfig)

object AppConfig:
  /** Reads configuration from environment variables, with defaults matching docker-compose.yml. */
  def fromEnv(env: Map[String, String] = sys.env): AppConfig =
    val searchTimeout = env.get("SEARCH_TIMEOUT_MS").flatMap(_.toLongOption).filter(_ > 0).getOrElse(1000L).millis
    AppConfig(
      httpPort = env.get("HTTP_PORT").flatMap(_.toIntOption).getOrElse(8090),
      db = DbConfig(
        url = env.getOrElse("DB_URL", "jdbc:mysql://localhost:3306/yelp"),
        user = env.getOrElse("DB_USER", "root"),
        password = env.getOrElse("DB_PASSWORD", "root"),
        poolSize = env.get("DB_POOL_SIZE").flatMap(_.toIntOption).getOrElse(10)
      ),
      openSearch = OpenSearchConfig(
        url = env.getOrElse("OPENSEARCH_URL", "http://localhost:9200"),
        index = env.getOrElse("OPENSEARCH_INDEX", "businesses"),
        queryTimeout = searchTimeout,
        requestTimeout = searchTimeout + 1.second
      )
    )
