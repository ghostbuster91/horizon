package horizon.api.datasources

import cats.effect.IO
import cats.effect.syntax.all.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.{Bridge, RepoAccess}
import horizon.objects.{ObjectStore, ObjectStoreError, ObjectStoreException, ObjectUri}
import horizon.occurrence.SourceText
import horizon.telemetry.Log

/** Fetches and decompresses one document's source text from object storage (ADR 0014).
  *
  * Backed by a `ZQuery` [[DataSource]] rather than `ZQuery.fromZIO` so repeated or aliased
  * `text` selections on the same document within a query deduplicate to one S3 GET and one
  * zstd decompression, and multi-document batches bound their S3 concurrency.
  *
  * Carries [[access]] per ADR 0013 so requests from distinct viewers never share a batch.
  */
final case class DocumentTextRequest(sourceUri: String, access: RepoAccess)
    extends Request[Throwable, String]

object DocumentTextDataSource {

  private val MaxConcurrency: Int = 8

  def live(
      objects: ObjectStore[IO]
  )(using runner: Bridge.Runner): DataSource[Any, DocumentTextRequest] =
    DataSource.fromFunctionBatchedZIO("DocumentText") { (requests: Chunk[DocumentTextRequest]) =>
      Bridge.task(loadAll(objects, runner.log(getClass.getName), requests.toList)).map { byUri =>
        requests.map(request => byUri.getOrElse(request.sourceUri, ""))
      }
    }

  private def loadAll(
      objects: ObjectStore[IO],
      logger: Log[IO],
      requests: List[DocumentTextRequest]
  ): IO[Map[String, String]] =
    requests
      .map(_.sourceUri)
      .distinct
      .parTraverseN(MaxConcurrency)(uri => loadOne(objects, logger, uri).map(uri -> _))
      .map(_.toMap)

  private def loadOne(objects: ObjectStore[IO], logger: Log[IO], uri: String): IO[String] =
    ObjectUri.parse(uri) match {
      case Left(error) =>
        logger.warn(s"Malformed document source URI $uri: ${error.message}").as("")
      case Right(parsed) =>
        objects
          .get(parsed)
          .flatMap(bytes => IO.blocking(SourceText.decode(bytes)))
          .flatMap {
            case Right(text) => IO.pure(text)
            case Left(error) =>
              // Per SourceTextError: a corrupt object costs one file its text rather than
              // failing the whole query or leaking internal object URIs to callers.
              logger.warn(s"Unreadable source text at $uri: ${error.message}").as("")
          }
          .recoverWith {
            case ObjectStoreException(ObjectStoreError.NotFound(_)) =>
              logger.warn(s"Missing source text object at $uri").as("")
            case ObjectStoreException(error) =>
              logger.error(s"Object storage error reading $uri: ${error.message}") *>
                IO.raiseError(IllegalStateException("object storage unavailable"))
          }
    }
}
