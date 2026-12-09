package horizon.cli

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}

import horizon.ingest.ReleaseClaim

/** What `horizon indexed` says a release publishes (ADR 0050 decision 4), from
  * `--packages <file>` or `--release-version <version>`.
  *
  * The file has a package and its version on each line, separated by whitespace: the
  * package as Horizon names it, which is what its symbols carry (`maven/<group>/<artifact>`,
  * a Go module's path). Blank lines and lines starting with `#` are skipped. The packages
  * need not share a version: a repository that publishes many artifacts, each at the
  * version it last changed at, lists them all.
  */
object ReleasePackages {

  /** One line: `Right(None)` for a line that says nothing. */
  def parseLine(line: String): Either[String, Option[(String, String)]] =
    line.trim match {
      case ""                                 => Right(None)
      case comment if comment.startsWith("#") => Right(None)
      case content                            =>
        content.split("\\s+").toList match {
          case name :: version :: Nil => Right(Some((name, version)))
          case _                      => Left(s"expected a package and a version, got: $content")
        }
    }

  def parse(text: String): Either[String, List[(String, String)]] =
    text.linesIterator.zipWithIndex.toList
      .traverse((line, index) => parseLine(line).leftMap(why => s"line ${index + 1}: $why"))
      .map(_.flatten.distinct)

  /** The claim `option` makes. A file that lists nothing is refused here, before anything
    * is asked: the server would refuse it too, since nothing would have been checked.
    */
  def claim(option: ReleaseOption): IO[ReleaseClaim] =
    option match {
      case ReleaseOption.Version(version) => IO.pure(ReleaseClaim.Version(version))
      case ReleaseOption.Packages(file)   =>
        Files[IO]
          .readUtf8(file)
          .compile
          .string
          .adaptError { case failure =>
            CliException(s"--packages: cannot read $file: ${failure.getMessage}")
          }
          .flatMap(text => IO.fromEither(parse(text).leftMap(why => CliException(s"$file, $why"))))
          .flatMap {
            case Nil      => IO.raiseError(CliException(s"--packages: $file lists no package"))
            case packages => IO.pure(ReleaseClaim.Packages(packages))
          }
    }
}

/** How `horizon indexed` was told what the release publishes. */
enum ReleaseOption {

  /** `--packages <file>`. */
  case Packages(file: Path)

  /** `--release-version <version>`: every package the snapshot provides, at this version. */
  case Version(version: String)
}
