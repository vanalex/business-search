package businesssearch.it

import cats.effect.{IO, Resource}
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.utility.{DockerImageName, MountableFile}

import java.nio.file.{Files, Path, Paths}

/** Files of the repository (under docker/), so containers use the same config as docker-compose. */
object RepoFiles:
  def apply(relative: String): Path =
    val root = Paths.get(sys.props.getOrElse("business-search.root", ".."))
    val file = root.resolve(relative).toAbsolutePath.normalize
    require(Files.isRegularFile(file), s"$file not found (is the business-search.root system property set?)")
    file

/** A throwaway MySQL with the same image, config and schema as docker-compose.yml. */
object MySqlContainer:
  val Image = "mysql:8.4.13"

  private def repoFile(relative: String): Path = RepoFiles(relative)

  val resource: Resource[IO, MySQLContainer] =
    Resource.make(
      IO.blocking {
        val container = new MySQLContainer(DockerImageName.parse(Image))
          .withDatabaseName("yelp")
          .withUsername("root")
          .withPassword("root")
          // Runs once on first start, exactly like the compose init directory.
          .withCopyFileToContainer(
            MountableFile.forHostPath(repoFile("docker/mysql/init/01-schema.sql")),
            "/docker-entrypoint-initdb.d/01-schema.sql"
          )
          // Binlog / GTID settings that Debezium needs; keeps SQL behaviour identical to compose.
          .withCopyFileToContainer(
            MountableFile.forHostPath(repoFile("docker/mysql/conf.d/cdc.cnf")),
            "/etc/mysql/conf.d/cdc.cnf"
          )
        container.start()
        container
      }
    )(container => IO.blocking(container.stop()))
