package horizon.ingest

import scala.concurrent.duration.FiniteDuration

import cats.effect.IO
import cats.syntax.all.*
import fs2.Stream
import scodec.bits.ByteVector

import horizon.objects.{ObjectStore, ObjectStoreException, ObjectUri, PresignedUpload, StoredObject}
import horizon.occurrence.{OccurrenceBlob, OccurrenceBlobContents, SourceText}

/** Reads a stored blob back as occurrences, from the URI a `document` row names.
  *
  * So a test can assert what ingest actually persisted rather than what it meant to. The
  * extension lives here rather than on the store because decoding is this module's
  * business: `modules/object-store` deals in bytes and has never heard of an occurrence.
  */
extension (objects: ObjectStore[IO]) {

  def blobAt(uri: String): IO[OccurrenceBlobContents] =
    for {
      parsed <- IO.fromEither(ObjectUri.parse(uri).leftMap(ObjectStoreException(_)))
      bytes  <- objects.get(parsed)
      blob   <- IO.fromEither(
                OccurrenceBlob.decode(bytes).left.map(error => RuntimeException(error.message))
              )
    } yield blob

  /** The source text a `document.source_uri` names (ADR 0014). */
  def sourceAt(uri: String): IO[String] =
    for {
      parsed <- IO.fromEither(ObjectUri.parse(uri).leftMap(ObjectStoreException(_)))
      bytes  <- objects.get(parsed)
      text   <-
        IO.fromEither(SourceText.decode(bytes).left.map(error => RuntimeException(error.message)))
    } yield text
}

/** An [[ObjectStore]] that runs a hook before every write or read, for a test that needs
  * to act partway through an ingest, or to make reading the upload fail or hang. Since
  * ADR 0014 every document stores its source text, so a count of `/sources/` writes is a
  * count of documents written.
  */
final class ObservingObjectStore(
    underlying: ObjectStore[IO],
    onPut: String => IO[Unit] = _ => IO.unit,
    onRead: ObjectUri => IO[Unit] = _ => IO.unit,
    onStat: String => IO[Unit] = _ => IO.unit
) extends ObjectStore[IO] {
  override def put(key: String, bytes: ByteVector): IO[ObjectUri] =
    onPut(key) *> underlying.put(key, bytes)
  override def get(uri: ObjectUri): IO[ByteVector]    = underlying.get(uri)
  override def read(uri: ObjectUri): Stream[IO, Byte] =
    Stream.exec(onRead(uri)) ++ underlying.read(uri)
  override def stat(key: String): IO[Option[StoredObject]] =
    onStat(key) *> underlying.stat(key)
  override def presignPut(key: String, expiresIn: FiniteDuration): IO[PresignedUpload] =
    underlying.presignPut(key, expiresIn)
  override def deletePrefix(prefix: String): IO[Int] = underlying.deletePrefix(prefix)
  override def delete(keys: List[String]): IO[Int]   = underlying.delete(keys)
  override def uriOf(key: String): ObjectUri         = underlying.uriOf(key)
}
