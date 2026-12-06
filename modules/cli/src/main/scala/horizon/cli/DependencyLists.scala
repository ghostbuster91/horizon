package horizon.cli

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}

import horizon.ingest.PackageCoordinate

/** The build's resolved dependency list `horizon upload` sends with the index (ADR 0036),
  * read from the `*dependencies.txt` files scip-java's build plugins write into the
  * targetroot: one per project, `group ⇥ artifact ⇥ version ⇥ path` lines (scip-notes §9).
  *
  * A line whose path is a directory is a project's own output (its classes or source
  * root), not a dependency. Its `group/artifact` is the build's own, and is left out at
  * every version, so that a sibling project listed as a dependency is not reported as one.
  */
object DependencyLists {

  /** Where scip-java leaves its targetroot by default: Maven's and sbt's, then Gradle's. */
  val DefaultTargetroots: List[String] = List("target/scip-targetroot", "build/scip-targetroot")

  /** One line of a dependency file. */
  final case class Line(group: String, artifact: String, version: String, path: Option[String])

  /** What was read, for the CI log. */
  final case class Read(files: List[Path], dependencies: Vector[PackageCoordinate], own: Int)

  /** `None` for a line that is not one: blank, short, or naming the `.` sentinel. */
  def parseLine(line: String): Option[Line] =
    line.split('\t').toList.map(_.trim) match {
      case group :: artifact :: version :: rest
          if List(group, artifact, version).forall(f => f.nonEmpty && f != ".") =>
        Line(group, artifact, version, rest.headOption.filter(_.nonEmpty)).some
      case _ => None
    }

  /** Horizon's name for a Maven package, as a SCIP symbol's coordinates spell it. */
  def packageName(group: String, artifact: String): String = s"maven/$group/$artifact"

  /** The dependencies `lines` describe, given which of their paths are directories. */
  def dependencies(
      lines: Vector[Line],
      isDirectory: String => Boolean
  ): (Vector[PackageCoordinate], Int) = {
    val own           = lines.filter(_.path.exists(isDirectory)).map(l => (l.group, l.artifact)).toSet
    val (owned, deps) = lines.partition(l => own((l.group, l.artifact)))
    val coordinates   =
      deps.map(l => PackageCoordinate(packageName(l.group, l.artifact), l.version)).distinct
    (coordinates, owned.map(l => (l.group, l.artifact)).distinct.size)
  }

  /** Reads `paths` (files, or directories whose top-level `*dependencies.txt` files are
    * read), or without any, the default targetroots under `root`. `None` when no file was
    * found: no list, which the server keeps apart from an empty one. An explicitly named
    * path that does not exist is an error, since it was asked for.
    */
  def read(paths: List[Path], root: Path): IO[Option[Read]] =
    for {
      files <-
        if paths.nonEmpty then paths.flatTraverse(explicit)
        else DefaultTargetroots.map(root / _).flatTraverse(listed)
      read <- files.toNel.traverse { _ =>
                for {
                  lines <- files.flatTraverse(readLines).map(_.toVector)
                  dirs  <-
                    lines.flatMap(_.path).distinct.filterA(p => Files[IO].isDirectory(Path(p)))
                  (deps, own) = dependencies(lines, dirs.toSet)
                } yield Read(files, deps, own)
              }
    } yield read

  /** The CI log's line about it. */
  def describe(read: Option[Read]): String =
    read match {
      case None =>
        "Dependencies: no *dependencies.txt found (pass --dependencies <targetroot>); this " +
          "snapshot will have no dependency list, so Horizon cannot say what it depends on."
      case Some(r) =>
        s"Dependencies: ${r.dependencies.size} resolved packages from ${r.files.size} file(s), " +
          s"${r.own} of the build's own artifacts left out."
    }

  private def explicit(path: Path): IO[List[Path]] =
    Files[IO].isDirectory(path).flatMap {
      case true  => listed(path)
      case false =>
        Files[IO].isRegularFile(path).flatMap { exists =>
          if exists then IO.pure(List(path))
          else IO.raiseError(CliException(s"--dependencies: no such file or directory: $path"))
        }
    }

  private def listed(directory: Path): IO[List[Path]] =
    Files[IO].isDirectory(directory).flatMap {
      case false => IO.pure(Nil)
      case true  =>
        Files[IO]
          .list(directory)
          .filter(_.fileName.toString.endsWith("dependencies.txt"))
          .evalFilter(Files[IO].isRegularFile)
          .compile
          .toList
          .map(_.sortBy(_.toString))
    }

  private def readLines(file: Path): IO[List[Line]] =
    Files[IO].readUtf8Lines(file).map(parseLine).unNone.compile.toList
}
