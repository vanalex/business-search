package businesssearch.config

final case class DbConfig(url: String, user: String, password: String, poolSize: Int)

final case class AppConfig(httpPort: Int, db: DbConfig)

object AppConfig:
  /** Reads configuration from environment variables, with defaults matching docker-compose.yml. */
  def fromEnv(env: Map[String, String] = sys.env): AppConfig =
    AppConfig(
      httpPort = env.get("HTTP_PORT").flatMap(_.toIntOption).getOrElse(8090),
      db = DbConfig(
        url = env.getOrElse("DB_URL", "jdbc:mysql://localhost:3306/yelp"),
        user = env.getOrElse("DB_USER", "root"),
        password = env.getOrElse("DB_PASSWORD", "root"),
        poolSize = env.get("DB_POOL_SIZE").flatMap(_.toIntOption).getOrElse(10)
      )
    )
