package horizon.ingest

import scala.concurrent.duration.*

import cats.syntax.all.*
import ciris.*

import horizon.db.DbConfig
import horizon.objects.S3Config

/** Everything the worker role (spec §4's "one binary, two roles") needs to start,
  * read from the environment — unlike [[DbConfig]] and [[S3Config]], which tests
  * construct by hand, nothing has needed to load either from outside the process until
  * now.
  */
final case class WorkerConfig(
    db: DbConfig,
    s3: S3Config,
    /** Whether to create the bucket and set its lifecycle rule at startup
      * (`Buckets.provision`). Off when the bucket is managed elsewhere, such as Terraform,
      * so the worker needs no bucket-level permissions.
      */
    provisionBucket: Boolean,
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

  private def gcPolicy: ConfigValue[Effect, GcPolicy] =
    (
      positiveInt("HORIZON_GC_DEFAULT_BRANCH_RETAIN", 3),
      // How long a release is kept at a time (ADR 0050): long enough for a version just
      // published to find its first consumer.
      nonNegativeDuration("HORIZON_GC_RELEASE_GRACE_PERIOD", 14.days),
      nonNegativeDuration("HORIZON_GC_FAILED_RETENTION", 24.hours),
      nonNegativeDuration("HORIZON_GC_SESSION_EXPIRED_RETENTION", 7.days),
      // Never zero: that would retire every branch and pull-request snapshot on each pass.
      positiveDuration("HORIZON_GC_BRANCH_IDLE_RETENTION", 30.days),
      // Never zero either: a source text is claimed before the document naming it is
      // written (ADR 0033), and with no grace GC could take it in between.
      positiveDuration("HORIZON_GC_SOURCE_TEXT_GRACE_PERIOD", 24.hours)
    ).parMapN(GcPolicy.apply)

  def fromEnv: ConfigValue[Effect, WorkerConfig] =
    (
      // One session per job doing a long transaction (spec §4): a handful of concurrent
      // jobs is the realistic ceiling for one worker process, unlike the API's many
      // short-lived queries.
      DbConfig.fromEnv(defaultMaxSessions = 4, defaultReadTimeout = 5.minutes),
      S3Config.fromEnv,
      env("HORIZON_S3_PROVISION_BUCKET").as[Boolean].default(true),
      env("HORIZON_WORKER_ID"),
      positiveInt("HORIZON_WORKER_MAX_ATTEMPTS", 5),
      positiveDuration("HORIZON_WORKER_MIN_POLL_INTERVAL", 2.seconds),
      positiveDuration("HORIZON_WORKER_MAX_POLL_INTERVAL", 30.seconds),
      positiveDuration("HORIZON_WORKER_LEASE_TIMEOUT", 15.minutes),
      positiveDuration("HORIZON_WORKER_MAINTENANCE_INTERVAL", 5.minutes),
      gcPolicy
    ).parMapN(WorkerConfig.apply)
}
