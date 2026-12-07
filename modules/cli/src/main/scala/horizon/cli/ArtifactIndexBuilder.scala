package horizon.cli

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import fs2.io.process.ProcessBuilder

/** An index ready to upload: the file, and the directory its documents' paths are under. */
final case class BuiltIndex(index: Path, sourceRoot: Path)

enum BuildFailure {

  /** There is nothing to index this artifact from. */
  case Unsupported(detail: String)

  /** It was tried and did not index. `detail` is the end of what the indexer said. */
  case Failed(detail: String)

  def detail: String
}

/** Turns what a Maven repository published into a SCIP index (ADR 0037, 0043). */
trait ArtifactIndexBuilder[F[_]] {

  /** Builds in `work`, an empty directory the caller owns and removes. */
  def build(artifact: FetchedArtifact, work: Path): F[Either[BuildFailure, BuiltIndex]]
}

object ArtifactIndexBuilder {

  /** scip-java as it is installed, and the JDK whose `javac` compiles Java sources and
    * whose classes the JDK's own references resolve against.
    */
  final case class Tools(scipJava: String, javaHome: Path)

  /** Finds the tools before the first job is claimed, so that an indexer that cannot index
    * says so at startup instead of failing every job it takes. That includes a scip-java
    * too old to have `index-artifact`.
    */
  def locate(scipJava: Option[Path], env: Map[String, String]): IO[Tools] =
    for {
      raw     <- scipJava.fold(onPath("scip-java", env))(IO.pure)
      launcher = raw.absolute.normalize
      real    <- Files[IO].realPath(launcher).adaptError { case _ =>
                CliException(s"scip-java is not at $raw")
              }
      regular    <- Files[IO].isRegularFile(real)
      executable <- Files[IO].isExecutable(real)
      _          <- IO.raiseUnless(regular && executable)(
             CliException(s"scip-java at $raw is not an executable file")
           )
      home <- javaHome(env).map(_.absolute.normalize)
      help <- run(List(launcher.toString, "index-artifact", "--help"), None, 2.minutes)
                .adaptError { case error: java.io.IOException =>
                  CliException(s"could not run $launcher: ${error.getMessage}")
                }
      _ <- IO.raiseUnless(help.exit == 0)(
             CliException(
               s"$launcher has no `index-artifact` command; the indexer needs a scip-java " +
                 s"that has (exit ${help.exit}):\n${help.tail}"
             )
           )
    } yield Tools(launcher.toString, home)

  private def onPath(name: String, env: Map[String, String]): IO[Path] =
    env
      .getOrElse("PATH", "")
      .split(java.io.File.pathSeparatorChar)
      .toList
      .filter(_.nonEmpty)
      .map(Path(_) / name)
      .findM(Files[IO].isExecutable)
      .flatMap(
        _.liftTo[IO](CliException(s"$name is not on PATH; install scip-java or pass --scip-java"))
      )

  private def javaHome(env: Map[String, String]): IO[Path] = {
    val candidates = (env.get("JAVA_HOME").toList ++ sys.props.get("java.home").toList).map(Path(_))
    candidates
      .findM(home => Files[IO].isExecutable(home / "bin" / "javac"))
      .flatMap(
        _.liftTo[IO](
          CliException(
            "the indexer needs a JDK, for javac: set JAVA_HOME to one (this JVM's home has none)"
          )
        )
      )
  }

  /** How much of an indexer's output is kept as the reason it failed. */
  private val OutputTail: Int = 3000

  /** Upper bound on subprocess output kept in memory (per stream), so that a chatty
    * compiler cannot run the indexer out of memory.
    */
  private val MaxCapturedChars: Int = 2 * 1024 * 1024

  def instance(tools: Tools, timeout: FiniteDuration): ArtifactIndexBuilder[IO] =
    new ArtifactIndexBuilder[IO] {

      def build(artifact: FetchedArtifact, work: Path): IO[Either[BuildFailure, BuiltIndex]] =
        artifact.sources match {
          case None      => IO.pure(Left(BuildFailure.Unsupported("it publishes no sources jar")))
          case Some(jar) =>
            (for {
              binary  <- ArtifactSources.entries(artifact.binary.jar)
              sources <- ArtifactSources.entries(jar)
              built   <- ArtifactSources
                         .unsupported(binary, sources)
                         .fold(index(artifact, jar, work))(why =>
                           IO.pure(Left(BuildFailure.Unsupported(why)))
                         )
            } yield built).recover { case limit: ArtifactSources.LimitExceeded =>
              Left(BuildFailure.Failed(limit.message))
            }
        }

      /** One `scip-java index-artifact` run, with every input given so that it resolves
        * nothing itself: what it reads is exactly what [[ArtifactSource]] fetched from the
        * repositories it was given. It names each document by its path in the sources jar,
        * and leaves a Java document's text out, so the sources are also unpacked here, for
        * the fill to read them from.
        */
      private def index(
          artifact: FetchedArtifact,
          sources: Path,
          work: Path
      ): IO[Either[BuildFailure, BuiltIndex]] = {
        val root      = work / "src"
        val temporary = work / "scip-java"
        val deps      = work / "dependencies.txt"
        val index     = work / "index.scip"
        for {
          _ <- Files[IO].createDirectories(root)
          _ <- Files[IO].createDirectories(temporary)
          _ <- ArtifactSources.unpack(
                 sources,
                 root,
                 entry => Option.when(ArtifactSources.isSource(entry))(entry)
               )
          _ <- fs2.Stream
                 .emit(dependenciesTxt(artifact.dependencies))
                 .through(Files[IO].writeUtf8(deps))
                 .compile
                 .drain
          ran <-
            run(
              indexArtifact(tools, artifact.binary, sources, deps, temporary, index),
              Some(work),
              timeout
            )
          built <- finished(ran, index, root)
        } yield built
      }

      private def finished(
          ran: Ran,
          index: Path,
          root: Path
      ): IO[Either[BuildFailure, BuiltIndex]] =
        Files[IO].exists(index).flatMap {
          case true if ran.exit == 0 =>
            Files[IO].size(index).map { size =>
              if size > 0 then Right(BuiltIndex(index, root))
              else Left(BuildFailure.Failed(s"scip-java wrote an empty index:\n${ran.tail}"))
            }
          case _ =>
            IO.pure(Left(BuildFailure.Failed(s"scip-java exited with ${ran.exit}:\n${ran.tail}")))
        }
    }

  /** The command line of an artifact's index. `--temporary-directory` keeps scip-java's own
    * files under `work`, which the caller removes even when a timeout kills the process.
    * `--no-default-repositories` is a second guard on what the first one, every input
    * given, already ensures: that scip-java fetches nothing.
    */
  private[cli] def indexArtifact(
      tools: Tools,
      binary: ResolvedJar,
      sourcesJar: Path,
      dependencies: Path,
      temporary: Path,
      output: Path
  ): List[String] =
    List(
      tools.scipJava,
      "index-artifact",
      "--coordinates",
      binary.coordinates.render,
      "--binary-jar",
      binary.jar.toString,
      "--sources-jar",
      sourcesJar.toString,
      "--dependencies",
      dependencies.toString,
      "--no-default-repositories",
      "--java-home",
      tools.javaHome.toString,
      "--temporary-directory",
      temporary.toString,
      "--output",
      output.toString
    )

  /** scip-java's `dependencies.txt`: which coordinates each jar on the artifact's classpath
    * is, so that a reference into it is attributed to that library. An empty file is an
    * artifact with no dependencies.
    */
  private[cli] def dependenciesTxt(dependencies: List[ResolvedJar]): String =
    dependencies.map { resolved =>
      val of = resolved.coordinates
      List(of.groupId, of.artifactId, of.version, resolved.jar.toString).mkString("\t") + "\n"
    }.mkString

  private final case class Ran(exit: Int, output: String) {
    def tail: String = output.takeRight(OutputTail)
  }

  /** Both streams are read as the process writes them, or a full pipe would stop it.
    * Each stream keeps at most [[MaxCapturedChars]] of tail output in memory, and stdout
    * and stderr are joined with a newline so stderr lines stay anchored at `^`.
    */
  private def run(
      command: List[String],
      directory: Option[Path],
      timeout: FiniteDuration
  ): IO[Ran] =
    directory
      .fold(ProcessBuilder(command.head, command.tail))(
        ProcessBuilder(command.head, command.tail).withWorkingDirectory
      )
      .spawn[IO]
      .use { process =>
        (
          drainBounded(process.stdout, MaxCapturedChars),
          drainBounded(process.stderr, MaxCapturedChars),
          process.exitValue
        ).parMapN((out, err, exit) => Ran(exit, joinOutput(out, err)))
      }
      .timeoutTo(
        timeout,
        IO.pure(Ran(-1, s"${command.take(2).mkString(" ")} did not finish within $timeout"))
      )

  private[cli] def drainBounded(stream: fs2.Stream[IO, Byte], maxChars: Int): IO[String] =
    stream
      .through(fs2.text.utf8.decode)
      .compile
      .fold(Vector.empty[String] -> 0) { case ((chunks, len), chunk) =>
        val next = chunks :+ chunk
        val size = len + chunk.length
        if size <= maxChars then (next, size)
        else trimHead(next, size, maxChars)
      }
      .map { case (chunks, _) =>
        val combined = chunks.mkString
        if combined.length > maxChars then combined.takeRight(maxChars) else combined
      }

  @annotation.tailrec
  private def trimHead(
      chunks: Vector[String],
      size: Int,
      maxChars: Int
  ): (Vector[String], Int) =
    if chunks.size <= 1 || size - chunks.head.length < maxChars then (chunks, size)
    else trimHead(chunks.tail, size - chunks.head.length, maxChars)

  private[cli] def joinOutput(out: String, err: String): String =
    if out.isEmpty then err
    else if err.isEmpty then out
    else if out.endsWith("\n") then out + err
    else s"$out\n$err"
}
