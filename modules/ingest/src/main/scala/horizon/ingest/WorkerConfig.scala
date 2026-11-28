package horizon.ingest

import java.net.URI

import scala.concurrent.duration.*

import cats.syntax.all.*
import ciris.*
import fs2.io.file.Path

import horizon.db.DbConfig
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
    workerId: String,
    maxAttempts: Int,
    minPollInterval: FiniteDuration,
    maxPollInterval: FiniteDuration
)

object WorkerConfig {

  private def dbConfig: ConfigValue[Effect, DbConfig] =
    (
      env("HORIZON_DB_HOST").default("localhost"),
      env("HORIZON_DB_PORT").as[Int].default(5432),
      env("HORIZON_DB_NAME").default("horizon"),
      env("HORIZON_DB_USER").default("horizon"),
      env("HORIZON_DB_PASSWORD").option,
      // One session per job doing a long transaction (spec §4): a handful of concurrent
      // jobs is the realistic ceiling for one worker process, unlike the API's many
      // short-lived queries, which is why this doesn't just take DbConfig's own default.
      env("HORIZON_DB_MAX_SESSIONS").as[Int].default(4)
    ).parMapN(DbConfig.apply)

  private def credentials: ConfigValue[Effect, Option[S3Credentials]] =
    (env("HORIZON_S3_ACCESS_KEY_ID").option, env("HORIZON_S3_SECRET_ACCESS_KEY").option)
      .parMapN((accessKeyId, secretAccessKey) =>
        (accessKeyId, secretAccessKey).mapN(S3Credentials.apply)
      )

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
      env("HORIZON_WORKER_ID"),
      env("HORIZON_WORKER_MAX_ATTEMPTS").as[Int].default(5),
      env("HORIZON_WORKER_MIN_POLL_INTERVAL").as[FiniteDuration].default(2.seconds),
      env("HORIZON_WORKER_MAX_POLL_INTERVAL").as[FiniteDuration].default(30.seconds)
    ).parMapN(WorkerConfig.apply)
}
