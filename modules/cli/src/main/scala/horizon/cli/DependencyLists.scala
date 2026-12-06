package horizon.cli

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}

import horizon.db.DependencyScope
import horizon.ingest.ResolvedDependency

/** The build's resolved dependency list `horizon upload` sends with the index (ADR 0036),
  * read from the files scip-java's build plugins write into the targetroot, one per
  * project. Two kinds, and a targetroot that has the first is read from it alone:
  *
  *   - `*.dependency-scopes.txt`, `group ⇥ artifact ⇥ version ⇥ scope` lines, which
  *     scip-java's sbt plugin writes: the project's external dependencies only, each with
  *     the scope the build put it in.
  *   - `*dependencies.txt`, `group ⇥ artifact ⇥ version ⇥ path` lines (scip-notes §9), which
  *     every build plugin writes: no scope, and the project's own coordinates mixed in. A
  *     line whose path is a directory is a project's own output (its classes or source
  *     root). Its `group/artifact` is the build's own, and is left out at every version, so
  *     that a sibling project listed as a dependency is not reported as one.
  */
object DependencyLists {

  /** Where scip-java leaves its targetroot by default: Maven's and sbt's, then Gradle's. */
  val DefaultTargetroots: List[String] = List("target/scip-targetroot", "build/scip-targetroot")

  /** One line of either file. `last` is the fourth field: a jar or directory in
    * `*dependencies.txt`, a scope in `*.dependency-scopes.txt`.
    */
  final case class Line(group: String, artifact: String, version: String, last: Option[String])

  /** A file to read, and which of the two kinds it is. */
  enum Source(val file: Path) {
    case Scoped(path: Path) extends Source(path)
    case Plain(path: Path)  extends Source(path)
  }

  /** What was read, for the CI log. */
  final case class Read(
      sources: List[Source],
      dependencies: Vector[ResolvedDependency],
      own: Int
  ) {
    def scoped: Int = sources.count(_.isInstanceOf[Source.Scoped])
  }

  private val ScopedSuffix: String = ".dependency-scopes.txt"
  private val PlainSuffix: String  = "dependencies.txt"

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

  /** The dependencies `*dependencies.txt` lines describe, given which of their paths are
    * directories, and how many of the build's own artifacts were left out.
    */
  def dependencies(
      lines: Vector[Line],
      isDirectory: String => Boolean
  ): (Vector[ResolvedDependency], Int) = {
    val own           = lines.filter(_.last.exists(isDirectory)).map(l => (l.group, l.artifact)).toSet
    val (owned, deps) = lines.partition(l => own((l.group, l.artifact)))
    val coordinates   =
      deps.map(l => ResolvedDependency(packageName(l.group, l.artifact), l.version)).distinct
    (coordinates, owned.map(l => (l.group, l.artifact)).distinct.size)
  }

  /** The dependencies `*.dependency-scopes.txt` lines describe. A scope this does not know
    * is no scope, which never hides a dependency.
    */
  def scoped(lines: Vector[Line]): Vector[ResolvedDependency] =
    lines.map(l =>
      ResolvedDependency(
        packageName(l.group, l.artifact),
        l.version,
        l.last.flatMap(DependencyScope.fromWireName(_).toOption)
      )
    )

  /** Reads `paths` (files, or targetroots), or without any, the default targetroots under
    * `root`. `None` when no file was found: no list, which the server keeps apart from an
    * empty one. An explicitly named path that does not exist is an error, since it was
    * asked for.
    */
  def read(paths: List[Path], root: Path): IO[Option[Read]] =
    for {
      sources <-
        if paths.nonEmpty then paths.flatTraverse(explicit)
        else DefaultTargetroots.map(root / _).flatTraverse(listed)
      read <- sources.toNel.traverse { _ =>
                for {
                  scopedLines <-
                    sources.collect { case Source.Scoped(f) => f }.flatTraverse(readLines)
                  plainLines <-
                    sources.collect { case Source.Plain(f) => f }.flatTraverse(readLines)
                  dirs <- plainLines
                            .flatMap(_.last)
                            .distinct
                            .filterA(p => Files[IO].isDirectory(Path(p)))
                  (plain, own) = dependencies(plainLines.toVector, dirs.toSet)
                } yield Read(
                  sources,
                  ResolvedDependency.merge(scoped(scopedLines.toVector) ++ plain),
                  own
                )
              }
    } yield read

  /** The CI log's line about it. */
  def describe(read: Option[Read]): String =
    read match {
      case None =>
        "Dependencies: no *dependencies.txt found (pass --dependencies <targetroot>); this " +
          "snapshot will have no dependency list, so Horizon cannot say what it depends on."
      case Some(r) =>
        val scopes =
          if r.scoped == r.sources.size then "with their scopes"
          else if r.scoped == 0 then "without scopes"
          else s"with scopes from ${r.scoped} of them"
        s"Dependencies: ${r.dependencies.size} resolved packages from ${r.sources.size} " +
          s"file(s), $scopes; ${r.own} of the build's own artifacts left out."
    }

  private def explicit(path: Path): IO[List[Source]] =
    Files[IO].isDirectory(path).flatMap {
      case true  => listed(path)
      case false =>
        Files[IO].isRegularFile(path).flatMap { exists =>
          if !exists then
            IO.raiseError(CliException(s"--dependencies: no such file or directory: $path"))
          else if path.fileName.toString.endsWith(ScopedSuffix) then
            IO.pure(List(Source.Scoped(path)))
          else IO.pure(List(Source.Plain(path)))
        }
    }

  /** A targetroot's scoped files if it has any, and its plain ones otherwise. */
  private def listed(directory: Path): IO[List[Source]] =
    Files[IO].isDirectory(directory).flatMap {
      case false => IO.pure(Nil)
      case true  =>
        (filesEndingIn(directory, ScopedSuffix), filesEndingIn(directory, PlainSuffix)).mapN {
          (scopedFiles, plainFiles) =>
            if scopedFiles.nonEmpty then scopedFiles.map(Source.Scoped(_))
            else plainFiles.map(Source.Plain(_))
        }
    }

  private def filesEndingIn(directory: Path, suffix: String): IO[List[Path]] =
    Files[IO]
      .list(directory)
      .filter(_.fileName.toString.endsWith(suffix))
      .evalFilter(Files[IO].isRegularFile)
      .compile
      .toList
      .map(_.sortBy(_.toString))

  private def readLines(file: Path): IO[List[Line]] =
    Files[IO].readUtf8Lines(file).map(parseLine).unNone.compile.toList
}
