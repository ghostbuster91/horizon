package horizon.client

import java.util.UUID

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{CopyFlag, CopyFlags, Files, Flags, Path, PosixPermission, PosixPermissions}
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*

/** `horizon login`'s result, per Horizon URL: the `hzs_` session bearer the editor sends
  * (ADR 0010). Kept in `$XDG_CONFIG_HOME/horizon/credentials` (`~/.config/...` when unset)
  * as a JSON object `{ "<url>": "<token>" }`, readable by the user alone.
  */
final class Credentials private (val file: Path) {

  def all: IO[Map[String, String]] =
    Files[IO].exists(file).flatMap {
      case false => IO.pure(Map.empty)
      case true  =>
        Files[IO].readUtf8(file).compile.string.flatMap { text =>
          IO.fromEither(
            parse(text)
              .flatMap(_.as[Map[String, String]])
              .leftMap(e =>
                IllegalStateException(s"unreadable credentials file $file: ${e.getMessage}")
              )
          )
        }
    }

  def get(url: String): IO[Option[String]] = all.map(_.get(Credentials.normalize(url)))

  def put(url: String, token: String): IO[Unit] =
    all.flatMap(existing => write(existing.updated(Credentials.normalize(url), token)))

  def remove(url: String): IO[Unit] =
    all.flatMap(existing => write(existing.removed(Credentials.normalize(url))))

  /** Written to a unique 0600 sibling and atomically moved over the old file, so the token
    * is never readable by anyone else, concurrent writes cannot clobber each other's temp
    * file, and a crash never leaves half a file.
    */
  private def write(entries: Map[String, String]): IO[Unit] = {
    val body = Json.fromFields(entries.toList.sortBy(_._1).map((k, v) => k -> v.asJson)).spaces2
    for {
      _ <-
        file.parent.traverse_(dir => Files[IO].createDirectories(dir, Some(Credentials.OwnerDir)))
      suffix <- IO(UUID.randomUUID().toString)
      temp    = file.resolveSibling(s".${file.fileName}.$suffix.tmp")
      _      <- (
             Files[IO].createFile(temp, Some(Credentials.OwnerOnly)) *>
               fs2.Stream
                 .emit(body + "\n")
                 .through(Files[IO].writeUtf8(temp, Flags.Write))
                 .compile
                 .drain *>
               Files[IO].move(temp, file, CopyFlags(CopyFlag.ReplaceExisting, CopyFlag.AtomicMove))
           ).onError(_ => Files[IO].deleteIfExists(temp).void.handleError(_ => ()))
    } yield ()
  }
}

object Credentials {

  private val OwnerOnly: PosixPermissions =
    PosixPermissions(PosixPermission.OwnerRead, PosixPermission.OwnerWrite)

  private val OwnerDir: PosixPermissions =
    PosixPermissions(
      PosixPermission.OwnerRead,
      PosixPermission.OwnerWrite,
      PosixPermission.OwnerExecute
    )

  /** The URL as a stable key: a trailing slash does not make a second login. */
  def normalize(url: String): String = url.trim.stripSuffix("/")

  def at(file: Path): Credentials = new Credentials(file)

  def default: IO[Credentials] =
    for {
      xdg  <- IO(sys.env.get("XDG_CONFIG_HOME").filter(_.nonEmpty))
      home <- IO(sys.props("user.home"))
    } yield at(xdg.fold(Path(home) / ".config")(Path(_)) / "horizon" / "credentials")
}
