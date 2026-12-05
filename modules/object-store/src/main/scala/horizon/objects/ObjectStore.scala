package horizon.objects

import java.time.Instant

import scala.concurrent.duration.FiniteDuration

import fs2.Stream
import scodec.bits.ByteVector

/** Where an object actually is.
  *
  * A pair rather than a string because the bucket is part of the address, and because the
  * bucket a blob was written to is not necessarily the one configured now — a bucket
  * rename or a migration leaves rows pointing at the old one, and reading them back has to
  * keep working. [[render]] is what goes into `document.occurrence_blob_uri`.
  */
final case class ObjectUri(bucket: String, key: String) {
  def render: String = s"${ObjectUri.Scheme}$bucket/$key"
}

object ObjectUri {

  /** `s3://` whatever the implementation is. The scheme names the protocol, not the
    * vendor, and every store this talks to speaks S3 (see [[S3Config]]).
    */
  val Scheme: String = "s3://"

  /** Parses what [[ObjectUri.render]] wrote.
    *
    * Strict: an unparseable URI is a corrupt row, and guessing a bucket for it would turn
    * that into a confusing `NotFound` somewhere else.
    */
  def parse(value: String): Either[ObjectStoreError, ObjectUri] = {
    val malformed = Left(ObjectStoreError.MalformedUri(value))
    if (!value.startsWith(Scheme)) malformed
    else {
      val rest = value.drop(Scheme.length)
      rest.indexOf('/') match {
        case -1    => malformed
        case slash =>
          val bucket = rest.take(slash)
          val key    = rest.drop(slash + 1)
          if (bucket.isEmpty || key.isEmpty) malformed else Right(ObjectUri(bucket, key))
      }
    }
  }
}

/** What the store knows about an object without fetching it. */
final case class StoredObject(sizeBytes: Long, eTag: String, lastModified: Instant)

/** A URL CI can `PUT` to, and when it stops working.
  *
  * [[requiredHeaders]] is what the signature covers beyond the URL itself. It is `host`
  * alone for the requests this module signs, which is what lets `curl --upload-file` work
  * with no further ceremony — but it is returned rather than assumed, because enabling a
  * checksum or a content type would add to it and the client has to know.
  */
final case class PresignedUpload(
    url: String,
    expiresAt: Instant,
    requiredHeaders: Map[String, List[String]]
)

/** Occurrence blobs and raw uploaded indexes (spec §3).
  *
  * Two quite different workloads behind one interface. Occurrence blobs are many, small
  * and written by ingest a document at a time; a raw `index.scip` is one object of
  * hundreds of megabytes that arrives over a presigned PUT and is read back by a worker.
  * Hence both [[get]] and [[read]]: a blob is decoded whole because zstd and the codec
  * need it whole, while an index must never be a `ByteVector` — the whole point of the
  * streaming reader is that peak memory scales with the largest document (spec §4).
  *
  * Keys versus URIs: methods that address *this* store take a key, and [[get]] and [[read]]
  * take a [[ObjectUri]] because they read back what a database row recorded.
  */
trait ObjectStore[F[_]] {

  /** Stores `bytes` under `key`, returning where they went.
    *
    * Overwrites. Ingest is idempotent on `(repo, commit_sha, tool_name)` (spec §4), so a
    * re-upload writes the same keys again — and with a deterministic blob format those are
    * the same bytes.
    */
  def put(key: String, bytes: ByteVector): F[ObjectUri]

  /** The whole object. Raises [[ObjectStoreError.NotFound]] when it is not there, because
    * every caller reached a URI through a row that claims it exists.
    */
  def get(uri: ObjectUri): F[ByteVector]

  /** The object as a stream, for things too large to hold. */
  def read(uri: ObjectUri): Stream[F, Byte]

  /** Size and etag, or `None` if the key is absent — the existence check, and how
    * `finalizeIndexUpload` tells a complete upload from a truncated one (§6).
    */
  def stat(key: String): F[Option[StoredObject]]

  /** A URL CI can upload to without credentials (spec §4, §6).
    *
    * The content length is deliberately *not* part of the signature. Pinning it would make
    * the URL fail for a client whose size estimate was off by a byte, while the check that
    * actually matters — the bytes that arrived are the size that was declared — is one
    * [[stat]] at finalize time, and catches a truncated upload too.
    */
  def presignPut(key: String, expiresIn: FiniteDuration): F[PresignedUpload]

  /** Deletes everything under `prefix`, returning how many objects went.
    *
    * The primitive retention needs: a snapshot's blobs are keyed by its id (spec §4), so
    * dropping one is a prefix delete and never a walk of the `document` rows.
    */
  def deletePrefix(prefix: String): F[Int]

  /** Deletes exactly these keys, returning how many objects went. A key with no object is
    * not an error: S3 answers a delete of one as done.
    *
    * What retention needs for an object no prefix singles out: a source text shared by a
    * repository's snapshots (ADR 0033), deleted once no document names it.
    */
  def delete(keys: List[String]): F[Int]

  /** Where `key` would be, for recording a location before anything is written to it —
    * which is what `createIndexUpload` has to do (§6).
    */
  def uriOf(key: String): ObjectUri
}

/** The ways object storage fails that a caller can act on. */
enum ObjectStoreError {

  case NotFound(uri: String)

  /** The *bucket* named in a stored URI is gone — a bucket rename or deletion, not a
    * missing object within it. Distinct from [[NotFound]] because the fix is different:
    * a missing key is this row's problem, a missing bucket is every row pointing at it.
    */
  case BucketNotFound(bucket: String)

  /** The store said no, or the network did. Retryable; a job that hits this is requeued
    * rather than failed.
    */
  case Unavailable(detail: String)

  case MalformedUri(uri: String)

  def message: String = this match {
    case NotFound(uri)        => s"no object at $uri"
    case BucketNotFound(name) => s"no such bucket: $name"
    case Unavailable(detail)  => s"object storage is unavailable: $detail"
    case MalformedUri(uri)    => s"not an object URI: $uri"
  }
}

/** Carries an [[ObjectStoreError]] through `F`'s error channel.
  *
  * No stack trace and no suppression: every one of these is raised at a known place and
  * the message says which, so the trace is cost without information.
  */
final case class ObjectStoreException(error: ObjectStoreError)
    extends RuntimeException(error.message, null, false, false)
