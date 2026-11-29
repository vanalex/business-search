package businesssearch.it

import cats.effect.{IO, Resource}
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName

import java.time.Duration

/** A throwaway single-node OpenSearch with the same image and settings as docker-compose.yml. */
final class OpenSearchContainer extends GenericContainer[OpenSearchContainer](DockerImageName.parse(OpenSearchContainer.Image)):
  withEnv("discovery.type", "single-node")
  withEnv("DISABLE_SECURITY_PLUGIN", "true")
  withEnv("DISABLE_INSTALL_DEMO_CONFIG", "true")
  withEnv("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m")
  withExposedPorts(9200)
  waitingFor(Wait.forHttp("/_cluster/health?wait_for_status=yellow").forPort(9200).forStatusCode(200))
  withStartupTimeout(Duration.ofMinutes(3))

  def url: String = s"http://$getHost:${getMappedPort(9200)}"

object OpenSearchContainer:
  val Image = "opensearchproject/opensearch:3.10.0"

  val resource: Resource[IO, OpenSearchContainer] =
    Resource.make(IO.blocking { val c = new OpenSearchContainer; c.start(); c })(c => IO.blocking(c.stop()))
