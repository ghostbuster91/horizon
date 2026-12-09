package horizon.cli

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}

import horizon.ingest.PackageAlias

/** The package aliases an upload states (ADR 0051), read from the files whatever indexed
  * the repository wrote: it knows the build.
  *
  * A `*.aliases.txt` file has one statement to a line, its fields separated by tabs or
  * spaces, packages named as Horizon names them (`maven/<group>/<artifact>`):
  *
  *   - two fields are an alias: the two names are builds of one package (`foo_3` and
  *     `foo_2.13`, a library's JVM and Scala.js artifacts). No version, no direction;
  *   - four fields are a copy: this package, at this version, carries that package, at
  *     that version, unchanged (a registry's bundle and a namespace it copies shapes of).
  *
  * Blank lines and lines starting with `#` say nothing. The files are looked for where
  * `*dependencies.txt` is ([[DependencyLists]]): the targetroots `--dependencies` names,
  * or scip-java's default ones under the source root. `--aliases <file>` names one
  * outright.
  */
object PackageAliasFiles {

  private val Suffix: String = ".aliases.txt"

  /** One line: `Right(None)` for a line that says nothing. */
  def parseLine(line: String): Either[String, Option[PackageAlias]] =
    line.trim match {
      case ""                                 => Right(None)
      case comment if comment.startsWith("#") => Right(None)
      case content                            =>
        content.split("\\s+").toList match {
          case name :: alias :: Nil =>
            checked(PackageAlias(name, alias), content)
          case name :: version :: carried :: carriedVersion :: Nil =>
            checked(PackageAlias(name, carried, Some((version, carriedVersion))), content)
          case _ =>
            Left(
              s"expected two package names, or a package, its version, the package it " +
                s"carries and that one's version, got: $content"
            )
        }
    }

  private def checked(alias: PackageAlias, line: String): Either[String, Option[PackageAlias]] =
    Either.cond(
      alias.wellFormed,
      Some(alias),
      s"an alias names two different packages, neither of them `.`, got: $line"
    )

  def parse(text: String): Either[String, Vector[PackageAlias]] =
    text.linesIterator.zipWithIndex.toVector
      .traverse((line, index) => parseLine(line).leftMap(why => s"line ${index + 1}: $why"))
      .map(_.flatten.distinct)

  /** What was read, for the CI log. */
  final case class Read(files: List[Path], aliases: Vector[PackageAlias]) {
    def copies: Int = aliases.count(_.versions.isDefined)
  }

  /** Where `*.aliases.txt` files are looked for: where the dependency lists are. Without
    * `--dependencies`, scip-java's default targetroots under `root`; with it, the
    * targetroots it names, and nowhere on account of a file it names.
    */
  def directories(dependencyPaths: List[Path], root: Path): IO[List[Path]] =
    if dependencyPaths.isEmpty then IO.pure(DependencyLists.DefaultTargetroots.map(root / _))
    else dependencyPaths.filterA(Files[IO].isDirectory)

  /** Reads `explicit` (`--aliases`), and every `*.aliases.txt` in `directories`. A file
    * named outright that does not exist is an error, since it was asked for; so is a line
    * that is not a statement, since an alias left out is a join silently missing.
    */
  def read(explicit: List[Path], directories: List[Path]): IO[Read] =
    for {
      _ <- explicit.traverse_ { file =>
             Files[IO].isRegularFile(file).flatMap { exists =>
               IO.raiseUnless(exists)(CliException(s"--aliases: no such file: $file"))
             }
           }
      found   <- directories.flatTraverse(listed)
      files    = (explicit ++ found).distinct
      aliases <- files.flatTraverse(file => readFile(file).map(_.toList))
    } yield Read(files, aliases.distinct.toVector)

  /** The CI log's line about it; nothing when no file was found, which is most builds. */
  def describe(read: Read): Option[String] =
    Option.when(read.files.nonEmpty)(
      s"Package aliases: ${read.aliases.size - read.copies} aliases and ${read.copies} " +
        s"copies from ${read.files.size} file(s)."
    )

  private def listed(directory: Path): IO[List[Path]] =
    Files[IO].isDirectory(directory).flatMap {
      case false => IO.pure(Nil)
      case true  =>
        Files[IO]
          .list(directory)
          .filter(_.fileName.toString.endsWith(Suffix))
          .evalFilter(Files[IO].isRegularFile)
          .compile
          .toList
          .map(_.sortBy(_.toString))
    }

  private def readFile(file: Path): IO[Vector[PackageAlias]] =
    Files[IO]
      .readUtf8(file)
      .compile
      .string
      .flatMap(text => IO.fromEither(parse(text).leftMap(why => CliException(s"$file, $why"))))
}
