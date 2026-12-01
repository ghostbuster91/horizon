package horizon.cli

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.{AccessDeniedException, InvalidPathException, NoSuchFileException}

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}

import horizon.occurrence.SourceText
import horizon.scip.index.{ScipMetadata, SourceLookup, SourceTexts}

/** The CI checkout as the source of `Document.text` (ADR 0014).
  *
  * `horizon upload` runs right after the indexer, in the same checkout, so the files the
  * index names are on disk next to it. This reads them, and nothing else:
  *
  *   - Paths are `Metadata.project_root` + `Document.relative_path`, as the indexer meant
  *     them. When `project_root` does not exist on this machine (the index was built in a
  *     container that mounted the checkout elsewhere), they resolve against the source root
  *     instead.
  *   - Every file is read through its real path, symlinks followed, and only if that lies
  *     under the source root. An index naming `../../etc/passwd`, an absolute path, or a
  *     symlink out of the repository gets [[SourceLookup.Refused]]: whatever the index says,
  *     the upload must not carry files from outside the repository.
  *   - Bytes are decoded as UTF-8, with malformed sequences replaced. SCIP's `text` is a
  *     protobuf `string`, so it cannot carry anything else.
  */
object CheckoutSources {

  /** Builds the per-index [[SourceTexts]] over `sourceRoot`.
    *
    * Fails if `sourceRoot` does not exist: that is a misconfigured CI step, not a missing
    * file, and uploading an index with no text at all because of it would only be noticed
    * when someone opens a file.
    */
  def instance(
      sourceRoot: Path,
      maxFileBytes: Long = SourceText.MaxUncompressedBytes.toLong
  ): IO[ScipMetadata => IO[SourceTexts[IO]]] =
    Files[IO]
      .realPath(sourceRoot)
      .adaptError { case _: NoSuchFileException =>
        CliException(s"--source-root does not exist: $sourceRoot")
      }
      .flatMap { root =>
        Files[IO].isDirectory(root).flatMap {
          case true =>
            IO.pure((metadata: ScipMetadata) =>
              forProjectRoot(root, metadata.projectRoot, maxFileBytes)
            )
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

  private def forProjectRoot(
      root: Path,
      projectRoot: String,
      maxFileBytes: Long
  ): IO[SourceTexts[IO]] =
    fileUri(projectRoot) match {
      case Left(reason) => IO.pure(refusingAll(reason))
      case Right(path)  =>
        Files[IO].isDirectory(path).flatMap {
          case true  => Files[IO].realPath(path).map(Checkout(root, _, maxFileBytes))
          case false => IO.pure(Checkout(root, root, maxFileBytes))
        }
    }

  private def fileUri(uri: String): Either[String, Path] =
    Either
      .catchNonFatal(Path.fromNioPath(java.nio.file.Path.of(URI.create(uri))))
      .leftMap(_ => s"project_root $uri is not a file:// URI")

  private def refusingAll(reason: String): SourceTexts[IO] =
    new SourceTexts[IO] {
      override def read(relativePath: String): IO[SourceLookup] =
        IO.pure(SourceLookup.Refused(reason))
    }

  private final case class Checkout(root: Path, base: Path, maxFileBytes: Long)
      extends SourceTexts[IO] {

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
