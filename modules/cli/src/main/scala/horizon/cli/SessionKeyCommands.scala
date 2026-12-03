package horizon.cli

import cats.effect.std.Console
import cats.effect.{ExitCode, IO}
import cats.syntax.all.*
import ciris.{ConfigValue, Effect}

import horizon.auth.{
  CipherKeyId,
  CipherKeys,
  KeyWrapping,
  RetireRefused,
  SessionCipherConfig,
  SessionCipherKeys,
  StoredCipherKey
}
import horizon.db.{DbConfig, Sessions}

/** `horizon session-key rotate|list|retire`: the session cipher's data keys (ADR 0024).
  *
  * Admin commands like `token`: they reach Postgres directly, with `HORIZON_DB_*`. They
  * also read the api role's `HORIZON_SESSION_CIPHER_*`, because a key belongs to a master:
  * `rotate` asks the master for the new key, and `list` and `retire` need its name to tell
  * the api's primary key from the rest.
  */
object SessionKeyCommands {

  private val config: ConfigValue[Effect, (DbConfig, SessionCipherConfig)] =
    (AdminDbConfig.fromEnv, SessionCipherConfig.fromEnv).parTupled

  val rotate: IO[ExitCode] =
    config.load[IO].flatMap { (db, cipher) =>
      KeyWrapping
        .instance(cipher)
        .use(CipherKeys.rotate(Sessions.single(db), _))
        .flatMap((id, _) =>
          Console[IO].println(
            s"Session cipher key ${id.value} is the primary of ${cipher.master}. " +
              s"Running api processes seal with it within ${CipherKeys.DefaultTtl.toMinutes} minutes."
          )
        )
        .as(ExitCode.Success)
    }

  val list: IO[ExitCode] =
    config.load[IO].flatMap { (db, cipher) =>
      Sessions
        .single(db)
        .use(SessionCipherKeys.sql(_).all)
        .flatMap(keys => Console[IO].println(formatTable(keys, cipher.master)))
        .as(ExitCode.Success)
    }

  def retire(id: CipherKeyId): IO[ExitCode] =
    config.load[IO].flatMap { (db, cipher) =>
      Sessions.single(db).use(SessionCipherKeys.sql(_).retire(id, cipher.master)).flatMap {
        case Right(()) =>
          Console[IO]
            .println(
              s"Retired session cipher key ${id.value}. Sessions sealed under it stop " +
                s"authenticating within ${CipherKeys.DefaultTtl.toMinutes} minutes."
            )
            .as(ExitCode.Success)
        case Left(RetireRefused.NoSuchKey) =>
          IO.raiseError(CliException(s"No session cipher key with id ${id.value}."))
        case Left(RetireRefused.Primary) =>
          IO.raiseError(
            CliException(
              s"Session cipher key ${id.value} is the primary of ${cipher.master}: run " +
                "`horizon session-key rotate` first, then retire it."
            )
          )
      }
    }

  /** `primary` seals new sessions; `active` only opens older ones; `other master` is a key
    * of a master this deployment is not configured with, which no api process loads.
    */
  def formatTable(keys: List[StoredCipherKey], master: String): String =
    if keys.isEmpty then "No session cipher keys found: the api makes the first one when it starts."
    else {
      val primary = keys.filter(_.master == master).map(_.id.value).maxOption
      val header  = "ID\tSTATUS\tMASTER\tCREATED_AT"
      val rows    = keys.map { key =>
        val status =
          if key.master != master then "other master"
          else if primary.contains(key.id.value) then "primary"
          else "active"
        s"${key.id.value}\t$status\t${key.master}\t${key.createdAt}"
      }
      (header :: rows).mkString("\n")
    }
}
