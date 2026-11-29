package horizon.cli

import java.net.URI
import java.nio.charset.StandardCharsets

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}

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
  *     protobuf `string`, so it cannot carry anything else, and the API already decodes
  *     mirror bytes the same way.
  */
object CheckoutSources {

  /** Builds the per-index [[SourceTexts]] over `sourceRoot`.
    *
    * Fails if `sourceRoot` does not exist: that is a misconfigured CI step, not a missing
    * file, and uploading an index with no text at all because of it would only be noticed
    * when someone opens a file.
    */
  def instance(sourceRoot: Path): IO[ScipMetadata => IO[SourceTexts[IO]]] =
    Files[IO]
      .realPath(sourceRoot)
      .adaptError { case _: java.nio.file.NoSuchFileException =>
        CliException(s"--source-root does not exist: $sourceRoot")
      }
      .map(root => metadata => forProjectRoot(root, metadata.projectRoot))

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

  private def forProjectRoot(root: Path, projectRoot: String): IO[SourceTexts[IO]] =
    fileUri(projectRoot) match {
      case Left(reason) => IO.pure(refusingAll(reason))
      case Right(path)  =>
        Files[IO].isDirectory(path).map { exists =>
          Checkout(root, if exists then path else root)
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

  private final case class Checkout(root: Path, base: Path) extends SourceTexts[IO] {

    override def read(relativePath: String): IO[SourceLookup] = {
      val relative = Path(relativePath)
      if relative.isAbsolute then IO.pure(SourceLookup.Refused("absolute path"))
      else {
        val candidate = (base / relative).normalize
        Files[IO].exists(candidate).flatMap {
          case false => IO.pure(SourceLookup.Missing)
          case true  =>
            Files[IO].realPath(candidate).flatMap { real =>
              if !real.startsWith(root) then
                IO.pure(SourceLookup.Refused(s"resolves outside the source root $root"))
              else
                Files[IO].isRegularFile(real).flatMap {
                  case false => IO.pure(SourceLookup.Refused("not a regular file"))
                  case true  =>
                    Files[IO]
                      .readAll(real)
                      .compile
                      .to(Array)
                      .map(bytes => SourceLookup.Found(String(bytes, StandardCharsets.UTF_8)))
                }
            }
        }
      }
    }
  }
}
