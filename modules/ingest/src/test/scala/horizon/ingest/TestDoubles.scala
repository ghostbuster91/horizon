package horizon.ingest

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import scodec.bits.ByteVector

import horizon.git.{GitBlob, GitMirrors, GitSnapshot, MirrorRepo}
import horizon.objects.{ObjectStore, ObjectStoreException, ObjectUri}
import horizon.occurrence.{OccurrenceBlob, OccurrenceBlobContents}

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
}

/** A git mirror that has every path, with a sha derived from the path.
  *
  * Enough for the write path: ingest only asks whether the file exists and what its blob
  * sha is. JGit against a real bare mirror is tested in `modules/git`.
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

/** A [[GitMirrors]] that never actually mirrors anything — [[IngestWorker]] opens one
  * before handing a [[GitSnapshot]] to [[SnapshotIngest]], and a real mirror needs a
  * clone url that resolves, which the worker's own tests have no business depending on.
  */
final class TestGitMirrors(snapshot: IO[GitSnapshot[IO]]) extends GitMirrors[IO] {
  override def open(repo: MirrorRepo, commitSha: String): Resource[IO, GitSnapshot[IO]] =
    Resource.eval(snapshot)
}

object TestGitMirrors {
  def always(snapshot: GitSnapshot[IO]): GitMirrors[IO] = TestGitMirrors(IO.pure(snapshot))

  def failing(error: Throwable): GitMirrors[IO] = TestGitMirrors(IO.raiseError(error))
}
