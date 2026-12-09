package horizon.cli

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.{AccessDeniedException, InvalidPathException, NoSuchFileException}

import cats.effect.IO
import cats.effect.std.Console
import cats.syntax.all.*
import fs2.Stream
import fs2.io.file.{Files, Path}
import io.circe.parser.parse

import horizon.client.WorkspaceRepo
import horizon.occurrence.SourceText
import horizon.scip.index.{IndexPlacement, ScipMetadata, SourceLookup, SourceTexts, UnindexedFile}

/** The CI checkout as the source of `Document.text` (ADR 0014), and what a job's indexes
  * are merged onto (ADR 0049).
  *
  * `horizon upload` runs right after the indexers, in the same checkout, so the files the
  * indexes name are on disk next to them. This reads them, and nothing else:
  *
  *   - Every file is read through its real path, symlinks followed, and only if that lies
  *     under the source root. An index naming `../../etc/passwd`, an absolute path, or a
  *     symlink out of the repository gets [[SourceLookup.Refused]]: whatever the index says,
  *     the upload must not carry files from outside the repository.
  *   - Bytes are decoded as UTF-8, with malformed sequences replaced. SCIP's `text` is a
  *     protobuf `string`, so it cannot carry anything else.
  *
  * The files no index names come from git instead, at `commit`: [[TrackedFiles]] (ADR
  * 0033), asked once for the whole checkout ([[files]]).
  *
  * **Where an index is rooted** ([[place]]). An indexer run in a subdirectory (a Go
  * module, a service of a monorepo) writes paths relative to that directory, and the
  * merged index names every file from the source root:
  *
  *   - `--index <file>=<directory>` says where, and is taken at its word.
  *   - Otherwise it is the index's `Metadata.project_root`, when that is a directory of
  *     this machine. It has to be the source root or lie under it.
  *   - A `project_root` that is not on this machine (the index was built in a container
  *     that mounted the checkout elsewhere), or that is no `file://` URI, says nothing. An
  *     index given alone is then taken as rooted at the source root. Among several it is
  *     refused, because a wrong guess would not fail: a module's `abc/def/X.go` would be
  *     filled, and named, from the root's `abc/def/` if there is one.
  */
final class CheckoutSources private (
    root: Path,
    commit: String,
    maxFileBytes: Long,
    readsText: Boolean
) {

  /** The source root, as the merged index's `Metadata.project_root`. */
  def projectRoot: String = root.toNioPath.toUri.toString

  /** The whole checkout: the tracked files no index names, and which indexed files git
    * does not track, both named from the source root.
    */
  def files: SourceTexts[IO] =
    if readsText then CheckoutSources.Checkout(root, root, Some(commit), maxFileBytes)
    else CheckoutSources.Nothing

  /** The same checkout for `--no-fill-text`: indexes are placed as before, and nothing is
    * read from the disk or from git.
    */
  def withoutText: CheckoutSources =
    new CheckoutSources(root, commit, maxFileBytes, readsText = false)

  /** Where the index `index`, whose metadata is `metadata`, is rooted. `alone` is whether
    * it is the only index of the upload.
    */
  def place(index: IndexArgument, alone: Boolean)(metadata: ScipMetadata): IO[IndexPlacement] =
    index.root match {
      case Some(directory) => stated(index, directory)
      case None            =>
        onThisMachine(metadata.projectRoot).flatMap {
          case Some(real)    => under(real, wrongRoot(index, s"its project_root $real"))
          case None if alone => IO.pure(at(root))
          case None          =>
            IO.raiseError(
              CliException(
                s"cannot tell where ${index.path} is rooted: its project_root " +
                  s"${metadata.projectRoot} is not a directory of this machine. With several " +
                  s"indexes, say where each such index was built: --index ${index.path}=<directory>."
              )
            )
        }
    }

  /** The real path of the directory `projectRoot` names, if it names one here. */
  private def onThisMachine(projectRoot: String): IO[Option[Path]] =
    CheckoutSources.fileUri(projectRoot) match {
      case None       => IO.none
      case Some(path) =>
        Files[IO].isDirectory(path).flatMap {
          case true  => Files[IO].realPath(path).map(Some(_))
          case false => IO.none
        }
    }

  private def stated(index: IndexArgument, directory: Path): IO[IndexPlacement] =
    Files[IO]
      .realPath(directory)
      .adaptError { case _: NoSuchFileException =>
        CliException(s"--index ${index.path}=$directory: $directory does not exist")
      }
      .flatTap { real =>
        Files[IO].isDirectory(real).flatMap { isDirectory =>
          IO.raiseUnless(isDirectory)(
            CliException(s"--index ${index.path}=$directory: $directory is not a directory")
          )
        }
      }
      .flatMap(real => under(real, wrongRoot(index, s"the directory given for it, $real,")))

  private def wrongRoot(index: IndexArgument, what: String): CliException =
    CliException(
      s"${index.path}: $what is not the source root $root or under it. An index is uploaded " +
        "with the checkout it was built from: pass that checkout as --source-root, or say " +
        s"where under it the index is rooted (--index ${index.path}=<directory>)."
    )

  private def under(base: Path, otherwise: => CliException): IO[IndexPlacement] =
    if base.startsWith(root) then IO.pure(at(base)) else IO.raiseError(otherwise)

  /** `base` is the source root or under it, and both are real paths. */
  private def at(base: Path): IndexPlacement =
    IndexPlacement(
      prefix = root.relativize(base).names.map(_.toString).filter(_.nonEmpty).mkString("/"),
      texts =
        if readsText then CheckoutSources.Checkout(root, base, None, maxFileBytes)
        else CheckoutSources.Nothing
    )
}

object CheckoutSources {

  /** The checkout at `sourceRoot`, of `commit`.
    *
    * Fails if `sourceRoot` does not exist: that is a misconfigured CI step, not a missing
    * file, and uploading an index with no text at all because of it would only be noticed
    * when someone opens a file.
    */
  def instance(
      sourceRoot: Path,
      commit: String,
      maxFileBytes: Long = SourceText.MaxUncompressedBytes.toLong
  ): IO[CheckoutSources] =
    validateRoot(sourceRoot).map(new CheckoutSources(_, commit, maxFileBytes, readsText = true))

  /** Source texts from a plain directory that is not a git checkout (e.g. an unpacked
    * Maven sources jar for `horizon indexer`, ADR 0037, 0043): fills indexed documents
    * directly from `sourceRoot` without consulting `Metadata.project_root` (which points to
    * scip-java's own working or temporary directory, not `sourceRoot`) and without looking
    * for git-tracked files.
    */
  def directory(
      sourceRoot: Path,
      maxFileBytes: Long = SourceText.MaxUncompressedBytes.toLong
  ): IO[ScipMetadata => IO[SourceTexts[IO]]] =
    validateRoot(sourceRoot).map { root => (_: ScipMetadata) =>
      IO.pure(Checkout(root, root, None, maxFileBytes))
    }

  private def validateRoot(sourceRoot: Path): IO[Path] =
    Files[IO]
      .realPath(sourceRoot)
      .adaptError { case _: NoSuchFileException =>
        CliException(s"--source-root does not exist: $sourceRoot")
      }
      .flatMap { root =>
        Files[IO].isDirectory(root).flatMap {
          case true  => IO.pure(root)
          case false =>
            IO.raiseError(CliException(s"--source-root is not a directory: $sourceRoot"))
        }
      }

  /** The top level of the git repository containing the working directory, or the
    * working directory itself when it is in none. `.git` may be a directory or, in a
    * worktree or submodule, a file.
    */
  def defaultRoot: IO[Path] =
    Files[IO].currentWorkingDirectory.flatMap { cwd =>
      def search(dir: Path): IO[Path] =
        Files[IO].exists(dir / ".git").flatMap {
          case true  => IO.pure(dir)
          case false => dir.parent.fold(IO.pure(cwd))(search)
        }
      search(cwd.absolute)
    }

  /** `None` for a `project_root` that is no `file://` URI: it names no directory. */
  private def fileUri(uri: String): Option[Path] =
    Either.catchNonFatal(Path.fromNioPath(java.nio.file.Path.of(URI.create(uri)))).toOption

  /** What `--no-fill-text` reads: no file has text, none is added, and nothing is known
    * of what git tracks.
    */
  private object Nothing extends SourceTexts[IO] {
    override def read(relativePath: String): IO[SourceLookup] = IO.pure(SourceLookup.Missing)

    override def unindexed(indexed: Set[String]): Stream[IO, UnindexedFile] = Stream.empty

    override def untracked(indexed: Set[String]): IO[Option[Set[String]]] = IO.none
  }

  private final case class Checkout(
      root: Path,
      base: Path,
      commit: Option[String],
      maxFileBytes: Long
  ) extends SourceTexts[IO] {

    override def unindexed(indexed: Set[String]): Stream[IO, UnindexedFile] =
      commit.fold(Stream.empty)(TrackedFiles.of(root, base, _, indexed))

    /** A plain directory ([[directory]]) has no commit, and so no word on what is tracked. */
    override def untracked(indexed: Set[String]): IO[Option[Set[String]]] =
      commit.flatTraverse(TrackedFiles.untracked(root, base, _, indexed))

    override def read(relativePath: String): IO[SourceLookup] =
      parsePath(relativePath) match {
        case Left(reason)                           => IO.pure(SourceLookup.Refused(reason))
        case Right(relative) if relative.isAbsolute =>
          IO.pure(SourceLookup.Refused("absolute path"))
        case Right(relative) =>
          val candidate = (base / relative).normalize
          // Check lexical confinement before touching the filesystem so paths outside
          // `root` are always refused without revealing whether the target exists.
          if !candidate.startsWith(root) then
            IO.pure(SourceLookup.Refused(s"resolves outside the source root $root"))
          else if containsGitSegment(root, candidate) then
            IO.pure(SourceLookup.Refused("inside .git metadata"))
          else readConfined(candidate)
      }

    private def readConfined(candidate: Path): IO[SourceLookup] =
      Files[IO]
        .realPath(candidate)
        .flatMap { real =>
          if !real.startsWith(root) then
            IO.pure(SourceLookup.Refused(s"resolves outside the source root $root"))
          else if containsGitSegment(root, real) then
            IO.pure(SourceLookup.Refused("inside .git metadata"))
          else
            Files[IO].isRegularFile(real).flatMap {
              case false => IO.pure(SourceLookup.Refused("not a regular file"))
              case true  =>
                Files[IO].size(real).flatMap { size =>
                  if size > maxFileBytes then
                    IO.pure(SourceLookup.Refused(s"exceeds $maxFileBytes-byte limit ($size bytes)"))
                  else
                    // Cap the read as well in case the file grows between `size` and `readAll`.
                    Files[IO]
                      .readAll(real)
                      .take(maxFileBytes + 1)
                      .compile
                      .to(Array)
                      .map { bytes =>
                        if bytes.length.toLong > maxFileBytes then
                          SourceLookup.Refused(s"exceeds $maxFileBytes-byte limit")
                        else SourceLookup.Found(String(bytes, StandardCharsets.UTF_8))
                      }
                }
            }
        }
        .recover {
          case _: NoSuchFileException   => SourceLookup.Missing
          case _: AccessDeniedException => SourceLookup.Refused("permission denied")
        }

    private def parsePath(raw: String): Either[String, Path] =
      Either
        .catchOnly[InvalidPathException](Path(raw))
        .leftMap(_ => "invalid path")

    /** Refuses `.git` (e.g. `.git/config`, where `actions/checkout` persists `GITHUB_TOKEN`)
      * anywhere under the source root, including submodule `.git` entries and symlinks.
      */
    private def containsGitSegment(root: Path, target: Path): Boolean =
      root.relativize(target).names.exists(_.toString == ".git")
  }
}

/** Which commit an upload is of: the one its index was built from.
  *
  * That is the commit checked out in the source root, for every uploader: an Actions job, a
  * Jenkins job, someone at their own machine. `GITHUB_SHA` is the same commit in a push's
  * job that checked out what it was started for, a merge commit pushed to `main` included,
  * and where it is not, the checkout is the truthful one and the server refuses the upload
  * against the job's token (ADR 0025). `--commit` overrides it, for an index built
  * somewhere else.
  *
  * A pull request's job is held to more, here, because the server cannot hold it to
  * anything: its token names no head commit.
  *
  *   - GHE starts it for a merge commit it made for the job, which is `GITHUB_SHA` there and
  *     what `actions/checkout` checks out unless told otherwise. That commit is in nobody's
  *     history, so its index would help no one, and its files are the merge's, the base
  *     branch's changes included, so it is not an index of the pull request's head either.
  *     It is refused.
  *   - The checkout must be the head commit the job was started for, which the event
  *     payload names. A checkout of something else (the branch by name, after it moved on;
  *     a commit the workflow made) is refused too: that job is out of date, and the newer
  *     one uploads the newer commit.
  */
object CheckoutCommit {

  private val Sha = "^([0-9a-f]{40}|[0-9a-f]{64})$".r

  /** `root` is the checkout the index was built from (the source root). */
  def forUpload(options: UploadOptions, root: Path): IO[String] =
    of(options.commitSource, root)

  def of(options: CommitSource, root: Path): IO[String] =
    WorkspaceRepo.headAt(root.toNioPath).flatMap { checkedOut =>
      if options.pullRequest then ofPullRequest(options, root, checkedOut)
      else
        // Outside a checkout, the commit an Actions job ran for is the next best word.
        options.commit
          .orElse(checkedOut)
          .orElse(options.jobCommit)
          .liftTo[IO](
            CliException(
              s"cannot tell which commit to upload: $root is not a git checkout. Pass --commit."
            )
          )
    }

  private def ofPullRequest(
      options: CommitSource,
      root: Path,
      checkedOut: Option[String]
  ): IO[String] = {
    def isMerge(commit: String): Boolean          = options.jobCommit.contains(commit)
    def mergeCommit(commit: String): CliException =
      CliException(
        s"this is a pull request's job and the commit to upload is its merge commit " +
          s"($commit), which is in nobody's history, so its index would help no one. Check " +
          "out the pull request's head before indexing: actions/checkout with " +
          "`ref: ${{ github.event.pull_request.head.sha }}`."
      )
    for {
      _ <- checkedOut.filter(isMerge).traverse_(commit => IO.raiseError(mergeCommit(commit)))
      // `--commit` says which commit the job means; otherwise it is the one GHE started it for.
      head <- options.commit.fold(headOf(options.eventPath))(IO.pure)
      _    <- IO.raiseWhen(isMerge(head))(mergeCommit(head))
      _    <- checkedOut match {
             case Some(commit) if commit != head =>
               IO.raiseError(
                 CliException(
                   s"the checkout at $root is at $commit, and this pull request's job is for " +
                     s"$head. An index is uploaded as the commit it was built from: check " +
                     "out `github.event.pull_request.head.sha`, or pass the commit that is " +
                     "checked out as --commit."
                 )
               )
             case Some(_) => IO.unit
             case None    =>
               Console[IO].errorln(
                 s"warning: $root is not a git checkout, so $head could not be checked " +
                   "against what was indexed."
               )
           }
    } yield head
  }

  /** The pull request's head commit, from the payload GHE leaves on the runner. */
  private def headOf(eventPath: Option[Path]): IO[String] = {
    def unknown(why: String): CliException =
      CliException(
        s"could not tell the pull request's head commit ($why). Pass it as --commit: " +
          "`${{ github.event.pull_request.head.sha }}`."
      )
    eventPath match {
      case None       => IO.raiseError(unknown("GITHUB_EVENT_PATH is not set"))
      case Some(path) =>
        Files[IO]
          .readUtf8(path)
          .compile
          .string
          .adaptError { case failure => unknown(s"$path: ${failure.getMessage}") }
          .flatMap { text =>
            parse(text)
              .flatMap(_.hcursor.downField("pull_request").downField("head").get[String]("sha"))
              .map(_.trim.toLowerCase)
              .toOption
              .filter(Sha.matches)
              .liftTo[IO](unknown(s"$path has no pull_request.head.sha"))
          }
    }
  }
}
