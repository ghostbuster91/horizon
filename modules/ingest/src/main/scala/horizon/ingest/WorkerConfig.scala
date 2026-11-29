package horizon.ingest

import java.net.URI

import scala.concurrent.duration.*

import cats.syntax.all.*
import ciris.*
import fs2.io.file.Path

import horizon.db.DbConfig
import horizon.git.GitCredentials
import horizon.objects.{S3Config, S3Credentials}

/** Everything the worker role (spec §4's "one binary, two roles") needs to start,
  * read from the environment — unlike [[DbConfig]] and [[S3Config]], which tests
  * construct by hand, nothing has needed to load either from outside the process until
  * now.
  */
final case class WorkerConfig(
    db: DbConfig,
    s3: S3Config,
    mirrorRoot: Path,
    gitCredentials: Option[GitCredentials],
    workerId: String,
    maxAttempts: Int,
    minPollInterval: FiniteDuration,
    maxPollInterval: FiniteDuration,
    leaseTimeout: FiniteDuration,
    maintenanceInterval: FiniteDuration,
    gc: GcPolicy
)

object WorkerConfig {

  private def positiveInt(name: String, defaultValue: Int): ConfigValue[Effect, Int] =
    env(name)
      .as[Int]
      .default(defaultValue)
      .flatMap(value =>
        if value > 0 then ConfigValue.default(value)
        else ConfigValue.failed(ConfigError(s"$name must be > 0, got $value"))
      )

  private def positiveDuration(
      name: String,
      defaultValue: FiniteDuration
  ): ConfigValue[Effect, FiniteDuration] =
    env(name)
      .as[FiniteDuration]
      .default(defaultValue)
      .flatMap(value =>
        if value > Duration.Zero then ConfigValue.default(value)
        else ConfigValue.failed(ConfigError(s"$name must be > 0, got $value"))
      )

  private def nonNegativeDuration(
      name: String,
      defaultValue: FiniteDuration
  ): ConfigValue[Effect, FiniteDuration] =
    env(name)
      .as[FiniteDuration]
      .default(defaultValue)
      .flatMap(value =>
        if value >= Duration.Zero then ConfigValue.default(value)
        else ConfigValue.failed(ConfigError(s"$name must be >= 0, got $value"))
      )

  private def gitCredentials: ConfigValue[Effect, Option[GitCredentials]] =
    (
      env("HORIZON_GIT_USERNAME").default("x-access-token"),
      env("HORIZON_GIT_TOKEN").secret.option
    ).parMapN((username, token) => token.map(secret => GitCredentials(username, secret.value)))

  private def gcPolicy: ConfigValue[Effect, GcPolicy] =
    (
      positiveInt("HORIZON_GC_DEFAULT_BRANCH_RETAIN", 3),
      nonNegativeDuration("HORIZON_GC_RELEASE_GRACE_PERIOD", 1.hour),
      nonNegativeDuration("HORIZON_GC_FAILED_RETENTION", 24.hours),
      nonNegativeDuration("HORIZON_GC_SESSION_EXPIRED_RETENTION", 7.days)
    ).parMapN(GcPolicy.apply)

  private def dbConfig: ConfigValue[Effect, DbConfig] =
    (
      env("HORIZON_DB_HOST").default("localhost"),
      env("HORIZON_DB_PORT").as[Int].default(5432),
      env("HORIZON_DB_NAME").default("horizon"),
      env("HORIZON_DB_USER").default("horizon"),
      // `.secret` redacts the password from any error ciris reports while loading or
      // decoding this value — unwrapped immediately after since `DbConfig.password`'s
      // own type (owned by `modules/db`) isn't part of this change.
      env("HORIZON_DB_PASSWORD").secret.option.map(_.map(_.value)),
      // One session per job doing a long transaction (spec §4): a handful of concurrent
      // jobs is the realistic ceiling for one worker process, unlike the API's many
      // short-lived queries, which is why this doesn't just take DbConfig's own default.
      env("HORIZON_DB_MAX_SESSIONS").as[Int].default(4)
    ).parMapN(DbConfig.apply)

  /** `(Option, Option).mapN` on `Option` itself only ever combines two `Some`s — one key
    * set without the other silently collapses to `None` ("no credentials configured")
    * instead of the half-configured pair it actually is, which would make the worker
    * start up access-denied against S3 rather than failing fast at config load.
    */
  private def credentials: ConfigValue[Effect, Option[S3Credentials]] =
    (
      env("HORIZON_S3_ACCESS_KEY_ID").option,
      env("HORIZON_S3_SECRET_ACCESS_KEY").secret.option
    ).parTupled
      .flatMap {
        case (Some(accessKeyId), Some(secretAccessKey)) =>
          ConfigValue.default(Some(S3Credentials(accessKeyId, secretAccessKey.value)))
        case (None, None)    => ConfigValue.default(None)
        case (Some(_), None) =>
          ConfigValue.failed(
            ConfigError(
              "HORIZON_S3_SECRET_ACCESS_KEY must be set when HORIZON_S3_ACCESS_KEY_ID is"
            )
          )
        case (None, Some(_)) =>
          ConfigValue.failed(
            ConfigError(
              "HORIZON_S3_ACCESS_KEY_ID must be set when HORIZON_S3_SECRET_ACCESS_KEY is"
            )
          )
      }

  private def s3Config: ConfigValue[Effect, S3Config] =
    (
      env("HORIZON_S3_BUCKET"),
      env("HORIZON_S3_REGION").default("garage"),
      env("HORIZON_S3_ENDPOINT").map(URI.create).option,
      credentials,
      env("HORIZON_S3_PATH_STYLE").as[Boolean].default(true),
      env("HORIZON_S3_RAW_UPLOAD_RETENTION_DAYS").as[Int].default(30)
    ).parMapN(S3Config.apply)

  def fromEnv: ConfigValue[Effect, WorkerConfig] =
    (
      dbConfig,
      s3Config,
      // No default: spec §7 names the mirror volume as a risk, so a worker started
      // without one pointed out should fail to start, not silently mirror into /tmp.
      env("HORIZON_GIT_MIRROR_ROOT").map(Path(_)),
      gitCredentials,
      env("HORIZON_WORKER_ID"),
      positiveInt("HORIZON_WORKER_MAX_ATTEMPTS", 5),
      positiveDuration("HORIZON_WORKER_MIN_POLL_INTERVAL", 2.seconds),
      positiveDuration("HORIZON_WORKER_MAX_POLL_INTERVAL", 30.seconds),
      positiveDuration("HORIZON_WORKER_LEASE_TIMEOUT", 15.minutes),
      positiveDuration("HORIZON_WORKER_MAINTENANCE_INTERVAL", 5.minutes),
      gcPolicy
    ).parMapN(WorkerConfig.apply)
}
