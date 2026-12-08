package horizon.cli

import java.nio.charset.StandardCharsets

import cats.effect.std.Console
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fs2.Stream
import fs2.io.file.{Files, Path}
import org.eclipse.jgit.errors.MissingObjectException
import org.eclipse.jgit.lib.{Constants, FileMode, ObjectId, ObjectReader, Repository}
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.treewalk.TreeWalk

import horizon.scip.index.{ScipDocument, UnindexedFile}

/** The files git tracks at the uploaded commit that the index does not name (ADR 0033).
  *
  * An indexer indexes the sources it compiles; a repository is more than that (its README,
  * build files, configuration, scripts in languages nothing indexed). `horizon upload`
  * sends those too, as documents with text and nothing else, so that every file of the
  * commit can be opened and searched by path.
  *
  * Read from git's object database at the commit, never from the working tree:
  *
  *   - It is exactly the commit's content, whatever the build did to the checkout, and a
  *     file the build wrote is untracked, so build outputs and stray local files never go.
  *   - No path is followed on disk, so nothing can lead outside the repository. A tracked
  *     symlink is skipped (its blob is the link's target, not a file), as is a submodule.
  *
  * Only what has text to show is sent. A file over [[MaxFileBytes]], one with a NUL byte
  * in its first [[BinaryProbeBytes]] (git's own test for binary), and an empty one come
  * back as [[UnindexedFile.Skipped]].
  */
object TrackedFiles {

  /** Far below what a stored text may be ([[horizon.occurrence.SourceText]]): these files
    * were not indexed, so a large one is data (a fixture, a lockfile, vendored minified
    * code) that nobody navigates, and it would be uploaded again by every job.
    */
  val MaxFileBytes: Long = 1024L * 1024L

  /** How far into a file git looks for a NUL byte to call it binary. */
  val BinaryProbeBytes: Int = 8000

  /** The tracked files of `commit` under `base`, minus those in `indexed`.
    *
    * Paths are relative to `base`, the directory the index's own paths are relative to, and
    * `indexed` is compared after the same normalization, so `./src/A.java` in an index
    * still names `src/A.java`. A file outside `root`, the source root, is never sent.
    *
    * A `root` in no git checkout, or a checkout without `commit`, sends nothing beyond the
    * index and says so on stderr: the upload itself is still good.
    */
  def of(
      root: Path,
      base: Path,
      commit: String,
      indexed: Set[String],
      maxFileBytes: Long = MaxFileBytes
  ): Stream[IO, UnindexedFile] = {
    val named = indexed.map(ScipDocument.normalizePath)
    Stream.resource(open(root)).flatMap {
      case None =>
        Stream.exec(warn(s"$root is not a git checkout, so only the indexed files are uploaded."))
      case Some(repo) =>
        Stream.eval(treeOf(repo, commit)).flatMap {
          case None =>
            Stream.exec(
              warn(
                s"commit $commit is not in the checkout at $root, so only the indexed files " +
                  "are uploaded."
              )
            )
          case Some((workTree, tree)) =>
            entries(repo, tree).evalMapFilter { (reader, entry) =>
              relativeTo(root, base, workTree / entry.path) match {
                case Some(path) if !named.contains(path) =>
                  read(reader, path, entry.blob, maxFileBytes).map(Some(_))
                case _ => IO.pure(None)
              }
            }
        }
    }
  }

  /** The paths of `indexed` that are no file of `commit` under `base` (ADR 0046): what the
    * build wrote rather than what was committed, so no code host shows them. Normalized as
    * [[ScipDocument.normalizePath]] does, which is how `document.relative_path` names them.
    *
    * A tracked symlink or submodule entry is not a file of the commit either ([[fileAt]]),
    * and a code host shows neither one's target at that path, so it counts as untracked.
    *
    * `None` when `root` is in no git checkout or `commit` is not in it: [[of]] has already
    * said so on stderr, and nothing is known. Only names are read, never a blob.
    */
  def untracked(
      root: Path,
      base: Path,
      commit: String,
      indexed: Set[String]
  ): IO[Option[Set[String]]] = {
    val named = indexed.map(ScipDocument.normalizePath)
    open(root).use {
      case None       => IO.none
      case Some(repo) =>
        treeOf(repo, commit).flatMap(_.traverse { (workTree, tree) =>
          entries(repo, tree)
            .map((_, entry) => relativeTo(root, base, workTree / entry.path))
            .unNone
            .filter(named.contains)
            .compile
            .to(Set)
            .map(named -- _)
        })
    }
  }

  /** A regular or executable file of the commit's tree, as git names it. */
  private final case class Entry(path: String, blob: ObjectId)

  private def open(root: Path): Resource[IO, Option[Repository]] =
    Resource.make(
      IO.blocking {
        val builder = FileRepositoryBuilder().findGitDir(root.toNioPath.toFile)
        Option(builder.getGitDir).flatMap { _ =>
          val repo = builder.build()
          if repo.isBare then {
            repo.close()
            None
          } else Some(repo)
        }
      }
    )(repo => IO.blocking(repo.foreach(_.close())))

  /** The work tree's real path, so that it compares with the source root's, and the
    * commit's tree. `None` when `commit` is not an object of this repository.
    */
  private def treeOf(repo: Repository, commit: String): IO[Option[(Path, ObjectId)]] =
    IO.blocking(Option(repo.resolve(s"$commit^{commit}")))
      .handleError(_ => None)
      .flatMap(_.traverse { id =>
        (
          Files[IO].realPath(Path.fromNioPath(repo.getWorkTree.toPath)),
          IO.blocking(repo.parseCommit(id).getTree.getId)
        ).tupled
      })

  /** Every file entry of `tree`, recursively, one at a time: the walk is never collected,
    * so a large repository costs one entry of memory, as the index's documents do.
    */
  private def entries(repo: Repository, tree: ObjectId): Stream[IO, (ObjectReader, Entry)] =
    for {
      reader <- Stream.resource(Resource.fromAutoCloseable(IO.blocking(repo.newObjectReader())))
      walk   <- Stream.resource(Resource.fromAutoCloseable(IO.blocking {
                val walk = TreeWalk(repo, reader)
                val _    = walk.addTree(tree)
                walk.setRecursive(true)
                walk
              }))
      entry <- Stream
                 .repeatEval(IO.blocking(Option.when(walk.next())(fileAt(walk))))
                 .unNoneTerminate
                 .unNone
    } yield (reader, entry)

  /** The walk's current entry, read before it moves on, if it is a regular or executable
    * file: not a symlink, a submodule or a tree.
    */
  private def fileAt(walk: TreeWalk): Option[Entry] =
    Option.when((walk.getFileMode(0).getBits & FileMode.TYPE_MASK) == FileMode.TYPE_FILE)(
      Entry(walk.getPathString, walk.getObjectId(0))
    )

  private def read(
      reader: ObjectReader,
      path: String,
      blob: ObjectId,
      maxFileBytes: Long
  ): IO[UnindexedFile] =
    IO.blocking(reader.getObjectSize(blob, Constants.OBJ_BLOB))
      .flatMap { size =>
        if size > maxFileBytes then
          IO.pure(UnindexedFile.Skipped(path, s"over the $maxFileBytes-byte limit ($size bytes)"))
        else if size == 0 then IO.pure(UnindexedFile.Skipped(path, "empty"))
        else
          IO.blocking(reader.open(blob, Constants.OBJ_BLOB).getBytes(maxFileBytes.toInt)).map {
            bytes =>
              if bytes.iterator.take(BinaryProbeBytes).contains(0.toByte) then
                UnindexedFile.Skipped(path, "binary")
              else UnindexedFile.Text(path, String(bytes, StandardCharsets.UTF_8))
          }
      }
      .recover { case _: MissingObjectException =>
        // Partial or sparse clones (`--filter=blob:none`) have the commit's tree without
        // every blob locally; skip unfetched files rather than aborting the upload.
        UnindexedFile.Skipped(path, "blob not in local clone")
      }

  /** `file` relative to `base`, `/`-separated, when it lies under both `base` and `root`. */
  private def relativeTo(root: Path, base: Path, file: Path): Option[String] = {
    val normalized = file.normalize
    Option
      .when(normalized.startsWith(root) && normalized.startsWith(base))(
        base.relativize(normalized).names.map(_.toString).mkString("/")
      )
      .filter(_.nonEmpty)
  }

  private def warn(message: String): IO[Unit] = Console[IO].errorln(s"warning: $message")
}
