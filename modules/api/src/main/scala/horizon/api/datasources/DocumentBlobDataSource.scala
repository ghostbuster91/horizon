package horizon.api.datasources

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.effect.syntax.all.*
import org.slf4j.LoggerFactory
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.{Bridge, RepoAccess}
import horizon.objects.{ObjectStore, ObjectStoreError, ObjectStoreException, ObjectUri}
import horizon.occurrence.{OccurrenceBlob, OccurrenceBlobContents}

/** Fetches and decodes one document's Tier 2 occurrence blob from object storage.
  *
  * Backed by a `ZQuery` [[DataSource]] so selecting multiple position/occurrence fields on
  * the same `Document` (e.g. `occurrences` + `hover` + `definition` + `references`) fetches
  * and zstd-decompresses the blob once per request instead of once per field.
  *
  * Carries [[access]] per ADR 0013 so requests from distinct viewers never share a batch.
  */
final case class DocumentBlobRequest(blobUri: String, access: RepoAccess)
    extends Request[Throwable, Option[OccurrenceBlobContents]]

object DocumentBlobDataSource {

  private val MaxConcurrency: Int = 8
  private val logger              = LoggerFactory.getLogger(getClass)

  def live(objects: ObjectStore[IO])(using Dispatcher[IO]): DataSource[Any, DocumentBlobRequest] =
    DataSource.fromFunctionBatchedZIO("DocumentBlob") { (requests: Chunk[DocumentBlobRequest]) =>
      Bridge.task(loadAll(objects, requests.toList)).map { byUri =>
        requests.map(request => byUri.getOrElse(request.blobUri, None))
      }
    }

  private def loadAll(
      objects: ObjectStore[IO],
      requests: List[DocumentBlobRequest]
  ): IO[Map[String, Option[OccurrenceBlobContents]]] =
    requests
      .map(_.blobUri)
      .distinct
      .parTraverseN(MaxConcurrency)(uri => loadOne(objects, uri).map(uri -> _))
      .map(_.toMap)

  private def loadOne(objects: ObjectStore[IO], uri: String): IO[Option[OccurrenceBlobContents]] =
    ObjectUri.parse(uri) match {
      case Left(error) =>
        IO(logger.warn("Malformed occurrence blob URI {}: {}", uri, error.message)).as(None)
      case Right(parsed) =>
        objects
          .get(parsed)
          .flatMap(bytes => IO.blocking(OccurrenceBlob.decode(bytes)))
          .flatMap {
            case Right(decoded) => IO.pure(Some(decoded))
            case Left(error)    =>
              IO(logger.warn("Unreadable occurrence blob at {}: {}", uri, error.message)).as(None)
          }
          .recoverWith {
            case ObjectStoreException(ObjectStoreError.NotFound(_)) =>
              IO(logger.warn("Missing occurrence blob object at {}", uri)).as(None)
            case ObjectStoreException(error) =>
              IO(logger.error("Object storage error reading {}: {}", uri, error.message)) *>
                IO.raiseError(IllegalStateException("object storage unavailable"))
          }
    }
}
