package horizon.cli

import java.util.zip.ZipFile

import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}

/** What an artifact's jars hold, and getting its sources onto disk where an indexer
  * expects them (ADR 0037). The jars come from a public repository and are still not
  * trusted: an entry is written only under the directory it was unpacked into, and only
  * so much of it.
  */
object ArtifactSources {

  /** How an artifact can be indexed, decided from what it published. */
  enum Plan {

    /** Scala 3: the binary jar carries TASTy, which is read as it is. Nothing is compiled. */
    case Tasty

    /** Java, and Kotlin beside it: the sources are compiled against the dependencies. */
    case Javac
  }

  /** Raised when an untrusted jar exceeds the per-file or cumulative unpack size budget. */
  final case class LimitExceeded(message: String) extends RuntimeException(message)

  /** No source file of a real library comes near this, and one that exceeds it fails
    * unpacking rather than being silently truncated.
    */
  val MaxFileBytes: Long = 16L * 1024 * 1024

  /** Cumulative cap on bytes unpacked from one jar, so a zip bomb with many entries cannot
    * exhaust disk space.
    */
  val MaxTotalBytes: Long = 512L * 1024 * 1024

  val MaxEntries: Int = 200_000

  def entries(jar: Path): IO[List[String]] =
    open(jar).use(zip =>
      IO.blocking(zip.entries.asScala.filterNot(_.isDirectory).map(_.getName).toList)
    )

  /** `Left` says why there is nothing to index this artifact from. */
  def plan(binary: List[String], sources: Option[List[String]]): Either[String, Plan] =
    sources match {
      case None                                              => Left("it publishes no sources jar")
      case Some(_) if binary.exists(_.endsWith(".tasty"))    => Right(Plan.Tasty)
      case Some(files) if files.exists(isCompiled)           => Right(Plan.Javac)
      case Some(files) if files.exists(_.endsWith(".scala")) =>
        Left("it is a Scala 2 library: it carries no TASTy, and Scala 2 sources are not compiled")
      case Some(_) => Left("its sources jar has no Java, Kotlin or Scala 3 source")
    }

  /** What `javac` and the Kotlin indexer are given. Not `META-INF`, where a multi-release
    * jar keeps second copies of its classes for other Java versions.
    */
  def isCompiled(entry: String): Boolean =
    (entry.endsWith(".java") || entry.endsWith(".kt")) && !entry.startsWith("META-INF/")

  /** Writes the entries `as` names under `root`, each at the path it gives, and returns
    * how many were written. A path that would leave `root` is skipped; an entry exceeding
    * `maxFileBytes` or a jar exceeding `maxTotalBytes` fails with [[LimitExceeded]].
    */
  def unpack(
      jar: Path,
      root: Path,
      as: String => Option[String],
      maxFileBytes: Long = MaxFileBytes,
      maxTotalBytes: Long = MaxTotalBytes
  ): IO[Int] =
    open(jar).use { zip =>
      IO.blocking(zip.entries.asScala.filterNot(_.isDirectory).take(MaxEntries).toList).flatMap {
        entries =>
          def loop(rest: List[java.util.zip.ZipEntry], written: Int, totalBytes: Long): IO[Int] =
            rest match {
              case Nil           => IO.pure(written)
              case entry :: tail =>
                as(entry.getName).flatMap(confined(root, _)) match {
                  case None         => loop(tail, written, totalBytes)
                  case Some(target) =>
                    val allowed = math.min(maxFileBytes, maxTotalBytes - totalBytes)
                    for {
                      _     <- target.parent.traverse_(Files[IO].createDirectories)
                      bytes <-
                        writeBounded(zip, entry, target, allowed, maxFileBytes, maxTotalBytes)
                      done <- loop(tail, written + 1, totalBytes + bytes)
                    } yield done
                }
            }
          loop(entries, 0, 0L)
      }
    }

  private def writeBounded(
      zip: ZipFile,
      entry: java.util.zip.ZipEntry,
      target: Path,
      allowed: Long,
      maxFileBytes: Long,
      maxTotalBytes: Long
  ): IO[Long] =
    fs2.io
      .readInputStream(IO.blocking(zip.getInputStream(entry)), ChunkSize)
      .take(allowed + 1L)
      .through(Files[IO].writeAll(target))
      .compile
      .drain *> Files[IO].size(target).flatMap { actual =>
      if actual > allowed then
        Files[IO].deleteIfExists(target) *> IO.raiseError(
          LimitExceeded(
            if actual > maxFileBytes then
              s"sources jar entry ${entry.getName} exceeds $maxFileBytes-byte limit"
            else s"unpacked sources exceed $maxTotalBytes-byte total limit"
          )
        )
      else IO.pure(actual)
    }

  /** `root/relative`, unless that is not under `root`. */
  private[cli] def confined(root: Path, relative: String): Option[Path] =
    if relative.isEmpty || relative.startsWith("/") || relative.contains('\u0000') then None
    else {
      val target = (root / relative).normalize
      Option.when(target.startsWith(root.normalize) && target != root.normalize)(target)
    }

  /** The source paths scip-java's TASTy reader asked for and did not find: what the
    * library's own build called its files, relative to that build's root, which is the
    * only place the paths are written down.
    */
  def missingTastySources(output: String): List[String] =
    MissingSource.findAllMatchIn(output).map(_.group(1)).toList.distinct

  private val MissingSource = """(?m)^warning: skipping (\S.*?): no such file under """.r

  /** Which sources-jar entry each recorded path is. A sources jar is laid out by package
    * (`cats/Functor.scala`) and a build by project (`core/src/main/scala/cats/Functor.scala`),
    * so the entry is the longest tail of the recorded path that the jar has. Returns the
    * pairs found, entry first, and the recorded paths with no entry.
    */
  def placeTastySources(
      recorded: List[String],
      entries: List[String]
  ): (List[(String, String)], List[String]) = {
    val known = entries.toSet
    recorded.partitionMap { path =>
      val segments = path.split('/').toList
      segments.tails
        .filter(_.nonEmpty)
        .map(_.mkString("/"))
        .find(known.contains)
        .map(_ -> path)
        .toLeft(path)
    }
  }

  private def open(jar: Path): Resource[IO, ZipFile] =
    Resource.fromAutoCloseable(IO.blocking(ZipFile(jar.toNioPath.toFile)))

  private val ChunkSize: Int = 64 * 1024
}
