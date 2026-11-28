package horizon.ingest

import cats.effect.{IO, Ref}
import scodec.bits.ByteVector

import horizon.git.{GitBlob, GitSnapshot}
import horizon.occurrence.{OccurrenceBlob, OccurrenceBlobContents}

/** An [[ObjectStore]] in a `Ref`.
  *
  * The real one is MinIO or S3 (spec §3). What these tests need from it is only that the
  * write path records a URI that resolves to the bytes it wrote, which is also the only
  * promise ingest relies on.
  */
final class InMemoryObjectStore(state: Ref[IO, Map[String, ByteVector]]) extends ObjectStore[IO] {

  override def put(key: String, bytes: ByteVector): IO[String] =
    state.update(_.updated(key, bytes)).as(s"memory://$key")

  override def get(uri: String): IO[ByteVector] =
    state.get.flatMap { stored =>
      IO.fromOption(stored.get(uri.stripPrefix("memory://")))(
        RuntimeException(s"no object at $uri")
      )
    }

  def keys: IO[Vector[String]] = state.get.map(_.keys.toVector.sorted)

  /** Decodes a stored blob, so a test can assert what ingest actually persisted rather
    * than what it meant to.
    */
  def blobAt(uri: String): IO[OccurrenceBlobContents] =
    get(uri).flatMap { bytes =>
      IO.fromEither(OccurrenceBlob.decode(bytes).left.map(error => RuntimeException(error.message)))
    }
}

object InMemoryObjectStore {
  def create: IO[InMemoryObjectStore] =
    Ref.of[IO, Map[String, ByteVector]](Map.empty).map(InMemoryObjectStore(_))
}

/** A git mirror that has every path, with a sha derived from the path.
  *
  * Enough for the write path: ingest only asks whether the file exists and what its blob
  * sha is. JGit against a real bare mirror comes with the rest of spec §4.
  */
object GitHasEverything extends GitSnapshot[IO] {

  override def blob(path: String): IO[Option[GitBlob]] =
    IO.pure(
      Some(GitBlob(sha = f"${path.hashCode.toLong & 0xffffffffL}%040x", lineCount = path.length))
    )

  override def contents(path: String): IO[Option[ByteVector]] =
    IO.pure(Some(ByteVector.encodeUtf8(path).fold(throw _, identity)))
}

/** A mirror missing one path, for the dirty-tree case spec §4 makes a warning. */
final class GitMissing(missing: String) extends GitSnapshot[IO] {

  override def blob(path: String): IO[Option[GitBlob]] =
    if (path == missing) IO.none else GitHasEverything.blob(path)

  override def contents(path: String): IO[Option[ByteVector]] =
    if (path == missing) IO.none else GitHasEverything.contents(path)
}
