package horizon.cli

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import fs2.io.process.ProcessBuilder
import io.circe.Json
import io.circe.syntax.*

/** An index ready to upload: the file, and the directory its documents' paths are under. */
final case class BuiltIndex(index: Path, sourceRoot: Path)

enum BuildFailure {

  /** There is nothing to index this artifact from. */
  case Unsupported(detail: String)

  /** It was tried and did not index. `detail` is the end of what the indexer said. */
  case Failed(detail: String)

  def detail: String
}

/** Turns what a Maven repository published into a SCIP index (ADR 0037). */
trait ArtifactIndexBuilder[F[_]] {

  /** Builds in `work`, an empty directory the caller owns and removes. */
  def build(artifact: FetchedArtifact, work: Path): F[Either[BuildFailure, BuiltIndex]]
}

object ArtifactIndexBuilder {

  /** scip-java as it is installed: its launcher, the directory of its jars, and the JDK
    * that runs its TASTy reader and whose `javac` compiles Java sources.
    */
  final case class Tools(scipJava: String, lib: Path, javaHome: Path) {
    def java: String = (javaHome / "bin" / "java").toString
  }

  /** Finds the tools before the first job is claimed, so that an indexer that cannot index
    * says so at startup instead of failing every job it takes.
    *
    * The jar directory is where a scip-java distribution keeps it, next to the launcher:
    * `share/scip-java/lib` (the Nix package) or `lib`. `--scip-java-lib` names it otherwise.
    */
  def locate(scipJava: Option[Path], lib: Option[Path], env: Map[String, String]): IO[Tools] =
    for {
      launcher <- scipJava.fold(onPath("scip-java", env))(IO.pure)
      real     <- Files[IO].realPath(launcher).adaptError { case _ =>
                CliException(s"scip-java is not at $launcher")
              }
      jars <- lib.fold(libNear(real))(IO.pure)
      home <- javaHome(env)
    } yield Tools(launcher.toString, jars, home)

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

  private def libNear(launcher: Path): IO[Path] = {
    val prefix     = launcher.parent.flatMap(_.parent)
    val candidates = prefix.toList.flatMap(p => List(p / "share" / "scip-java" / "lib", p / "lib"))
    candidates
      .findM(dir =>
        Files[IO].list(dir).exists(isTastyReader).compile.lastOrError.handleError(_ => false)
      )
      .flatMap(
        _.liftTo[IO](
          CliException(
            s"cannot find scip-java's jars near $launcher (looked in ${candidates.mkString(", ")}); " +
              "pass --scip-java-lib"
          )
        )
      )
  }

  private def isTastyReader(jar: Path): Boolean =
    jar.fileName.toString.startsWith("scip-tasty")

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

  /** Upper bound on subprocess output kept in memory (per stream), large enough to retain
    * all missing-source warnings from TASTy while preventing OOM on chatty compiler errors.
    */
  private val MaxCapturedChars: Int = 2 * 1024 * 1024

  def instance(tools: Tools, timeout: FiniteDuration): ArtifactIndexBuilder[IO] =
    new ArtifactIndexBuilder[IO] {

      def build(artifact: FetchedArtifact, work: Path): IO[Either[BuildFailure, BuiltIndex]] =
        (for {
          binary  <- ArtifactSources.entries(artifact.binary.jar)
          sources <- artifact.sources.traverse(ArtifactSources.entries)
          built   <- (ArtifactSources.plan(binary, sources), artifact.sources, sources) match {
                     case (Left(why), _, _)                                             => IO.pure(Left(BuildFailure.Unsupported(why)))
                     case (Right(ArtifactSources.Plan.Tasty), Some(jar), Some(entries)) =>
                       tasty(artifact, jar, entries, work)
                     case (Right(ArtifactSources.Plan.Javac), Some(jar), Some(_)) =>
                       javac(artifact, jar, work)
                     case _ =>
                       IO.pure(Left(BuildFailure.Unsupported("it publishes no sources jar")))
                   }
        } yield built).recover { case limit: ArtifactSources.LimitExceeded =>
          Left(BuildFailure.Failed(limit.message))
        }

      /** Compiles the sources jar as scip-java's manual build does: `javac` with the SCIP
        * plugin, against the dependencies. The artifact's own binary jar is on the classpath
        * too. Nothing is read from it, since every class in it is being compiled from
        * source; it is there because scip-java names a symbol's package by the jar its
        * class is found in, and that is what gives these definitions their coordinates.
        */
      private def javac(
          artifact: FetchedArtifact,
          sources: Path,
          work: Path
      ): IO[Either[BuildFailure, BuiltIndex]] = {
        val (root, targetroot, config, index) = layout(work)
        val classpath                         = (artifact.dependencies :+ artifact.binary).map(_.jar.toString)
        for {
          _ <- Files[IO].createDirectories(root)
          _ <- ArtifactSources.unpack(
                 sources,
                 root,
                 entry => Option.when(ArtifactSources.isCompiled(entry))(entry)
               )
          _   <- write(config, javacConfig(classpath, tools.javaHome).noSpaces)
          ran <- run(
                   List(
                     tools.scipJava,
                     "index",
                     "--cwd",
                     root.toString,
                     "--build-tool=SCIP",
                     "--scip-config",
                     config.toString,
                     "--targetroot",
                     targetroot.toString,
                     "--output",
                     index.toString
                   ),
                   work
                 )
          built <- finished(ran, index, root)
        } yield built
      }

      /** Reads the binary jar's TASTy. scip-java's reader wants each source file where the
        * library's build had it, and the sources jar keeps them by package, so it is run
        * twice: once to learn the paths it looks for, then with the files put there.
        */
      private def tasty(
          artifact: FetchedArtifact,
          sources: Path,
          entries: List[String],
          work: Path
      ): IO[Either[BuildFailure, BuiltIndex]] = {
        val (root, targetroot, _, index) = layout(work)
        val meta                         = work / "meta"
        val read                         = List(
          tools.java,
          "-cp",
          s"${tools.lib}/*",
          "org.scip_code.scip_java.tasty.Main",
          "--sourceroot",
          root.toString,
          "--targetroot",
          targetroot.toString,
          "--classpath",
          artifact.dependencies.map(_.jar.toString).mkString(java.io.File.pathSeparator),
          artifact.binary.jar.toString
        )
        for {
          _               <- Files[IO].createDirectories(root)
          probe           <- run(read, work)
          recorded         = ArtifactSources.missingTastySources(probe.output)
          (placed, absent) = ArtifactSources.placeTastySources(recorded, entries)
          built           <-
            if placed.isEmpty then
              IO.pure(
                Left(
                  BuildFailure.Failed(
                    if recorded.isEmpty then
                      s"scip-java's TASTy reader named no source file:\n${probe.tail}"
                    else
                      s"none of the ${recorded.size} source files its TASTy names (${recorded.take(3).mkString(", ")}, ...) is in its sources jar"
                  )
                )
              )
            else
              for {
                _ <- ArtifactSources.unpack(sources, root, placed.toMap.get)
                _ <- Files[IO].deleteRecursively(targetroot).handleError(_ => ())
                // It exits with 1 when any file is still missing, so a non-zero exit alone
                // is not fatal; a timeout (-1) or producing no SCIP shards at all is.
                second <- run(read, work)
                shards <- hasShards(targetroot)
                built  <-
                  if second.exit == -1 then IO.pure(Left(BuildFailure.Failed(second.tail)))
                  else if !shards then
                    IO.pure(
                      Left(
                        BuildFailure.Failed(
                          s"scip-java's TASTy reader produced no SCIP shards (exit ${second.exit}):\n${second.tail}"
                        )
                      )
                    )
                  else
                    for {
                      _   <- Files[IO].createDirectories(meta)
                      _   <- write(meta / "self.dependencies.txt", dependenciesTxt(artifact))
                      ran <- run(
                               List(
                                 tools.scipJava,
                                 "aggregate",
                                 "--cwd",
                                 root.toString,
                                 "--output",
                                 index.toString,
                                 "--targetroot",
                                 targetroot.toString,
                                 "--targetroot",
                                 meta.toString
                               ),
                               work
                             )
                      built <- finished(ran, index, root)
                    } yield built.leftMap {
                      case BuildFailure.Failed(detail) if absent.nonEmpty =>
                        BuildFailure.Failed(
                          s"$detail\n(${absent.size} source files were not in its sources jar)"
                        )
                      case other => other
                    }
              } yield built
        } yield built
      }

      private def layout(work: Path): (Path, Path, Path, Path) =
        (work / "src", work / "targetroot", work / "scip-java.json", work / "index.scip")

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

      private def write(file: Path, contents: String): IO[Unit] =
        fs2.Stream.emit(contents).through(Files[IO].writeUtf8(file)).compile.drain

      private final case class Ran(exit: Int, output: String) {
        def tail: String = output.takeRight(OutputTail)
      }

      /** Both streams are read as the process writes them, or a full pipe would stop it.
        * Each stream keeps at most [[MaxCapturedChars]] of tail output in memory, and stdout
        * and stderr are joined with a newline so stderr lines stay anchored at `^`.
        */
      private def run(command: List[String], directory: Path): IO[Ran] =
        ProcessBuilder(command.head, command.tail)
          .withWorkingDirectory(directory)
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
    }

  /** Whether scip-java's TASTy reader indexed anything. It writes no SemanticDB: each source
    * file becomes one SCIP shard, `META-INF/scip/<relative source>.scip` under the targetroot,
    * the layout of the javac and kotlinc plugins, which `scip-java aggregate` reads.
    */
  private[cli] def hasShards(targetroot: Path): IO[Boolean] = {
    val shards = targetroot / "META-INF" / "scip"
    Files[IO]
      .isDirectory(shards)
      .ifM(
        Files[IO]
          .walk(shards)
          .evalFilter(Files[IO].isRegularFile)
          .exists(_.fileName.toString.endsWith(".scip"))
          .compile
          .lastOrError
          .handleError(_ => false),
        IO.pure(false)
      )
  }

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

  /** scip-java's manual build file. `-proc:none`: an annotation processor is the library's
    * own build's business, and running one here would be running code from the jar.
    */
  private[cli] def javacConfig(classpath: List[String], javaHome: Path): Json =
    Json.obj(
      "javaHome"     -> javaHome.toString.asJson,
      "classpath"    -> classpath.asJson,
      "javacOptions" -> List("-proc:none").asJson
    )

  /** scip-java's `dependencies.txt`: which coordinates each jar on the classpath is, the
    * artifact's own first. This is where a TASTy index gets its packages from.
    */
  private[cli] def dependenciesTxt(artifact: FetchedArtifact): String =
    (artifact.binary :: artifact.dependencies)
      .map { resolved =>
        val of = resolved.coordinates
        List(of.groupId, of.artifactId, of.version, resolved.jar.toString).mkString("\t")
      }
      .mkString("", "\n", "\n")
}
