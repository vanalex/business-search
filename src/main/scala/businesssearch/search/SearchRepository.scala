package businesssearch.search

import businesssearch.config.OpenSearchConfig
import businesssearch.domain.*
import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import org.http4s.circe.*
import org.http4s.client.Client
import org.http4s.{Method, Request, Uri}

import java.io.IOException
import java.util.concurrent.TimeoutException

trait SearchRepository:
  /** Fails with a [[SearchFailure]] when the backend times out or is unavailable. */
  def search(query: SearchQuery): IO[SearchResult]

/** Queries the OpenSearch index over its REST API. */
final class OpenSearchRepository(client: Client[IO], baseUri: Uri, config: OpenSearchConfig) extends SearchRepository:

  // ignore_unavailable: before the indexer has written anything the index does not exist yet;
  // that is an empty result, not an error.
  private val searchUri = (baseUri / config.index / "_search").withQueryParam("ignore_unavailable", "true")

  def search(query: SearchQuery): IO[SearchResult] =
    val request = Request[IO](Method.POST, searchUri).withEntity(OpenSearchQuery.body(query, config.queryTimeout))
    val call = client
      .run(request)
      .use { resp =>
        if resp.status.isSuccess then resp.as[Json].flatMap(json => IO.fromEither(OpenSearchQuery.parse(query, json)))
        else
          resp.bodyText.compile.string.flatMap { body =>
            val message = s"OpenSearch answered ${resp.status.code}: ${body.take(500)}"
            if resp.status.code >= 500 || resp.status.code == 429 then IO.raiseError(SearchFailure.Unavailable(message))
            else IO.raiseError(IllegalStateException(message)) // a 4xx means we built a bad query: a bug
          }
      }
      .adaptError {
        case e: SearchFailure     => e
        case e: TimeoutException  => SearchFailure.Timeout(s"OpenSearch did not answer: ${e.getMessage}")
        case e: IOException       => SearchFailure.Unavailable(s"OpenSearch is unreachable at $baseUri: $e", e)
      }

    call.timeoutTo(
      config.requestTimeout,
      IO.raiseError(SearchFailure.Timeout(s"OpenSearch did not answer within ${config.requestTimeout.toMillis}ms"))
    )
