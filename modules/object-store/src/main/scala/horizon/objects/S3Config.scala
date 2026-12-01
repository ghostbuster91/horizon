package horizon.objects

import java.net.URI

import cats.syntax.all.*
import ciris.*

/** Static credentials, for a self-hosted store that has no instance metadata to ask.
  *
  * `None` in [[S3Config.credentials]] means the SDK's default provider chain instead —
  * environment, profile, or an IAM role — which is how this runs on real AWS.
  */
final case class S3Credentials(accessKeyId: String, secretAccessKey: String)

/** Where the bucket is and how to talk to it.
  *
  * **S3-compatible, not S3.** This is a self-hosted deployment, so the realistic target is
  * an S3 API in front of local disks. Spec §3 named MinIO; nixpkgs now marks it insecure
  * and abandoned upstream, with unfixed CVEs, so the maintained self-hosted options are
  * Garage and SeaweedFS — and the tests run against Garage for that reason. None of this
  * reaches the code: the client is the AWS SDK either way, and the two settings that make
  * it work against a non-AWS endpoint are [[endpoint]] and [[pathStyle]].
  */
final case class S3Config(
    bucket: String,
    /** Meaningful on AWS; part of the signature everywhere else, so it has to match what
      * the server expects (Garage's default is `garage`).
      */
    region: String,
    /** `None` for real AWS, which resolves its own endpoint from the region. */
    endpoint: Option[URI],
    credentials: Option[S3Credentials],
    /** `bucket.host` is virtual-hosted style and needs wildcard DNS; `host/bucket` is path
      * style and needs nothing. Self-hosted stores want path style, which is why it
      * defaults to "whenever an endpoint was overridden".
      */
    pathStyle: Boolean,
    /** Spec §3: a branch-head upload is kept 30 days, for reingest and debugging.
      *
      * Whole days because that is the only unit S3 lifecycle expiration has — a
      * `FiniteDuration` here would promise a precision the API does not have.
      */
    rawUploadRetentionDays: Int = 30
)

object S3Config {

  /** The `HORIZON_S3_*` variables the api and worker roles read.
    *
    * On AWS: set `HORIZON_S3_BUCKET` and `HORIZON_S3_REGION`, and leave endpoint, keys,
    * and `HORIZON_S3_PATH_STYLE` unset so the SDK resolves the regional endpoint, uses
    * virtual-hosted style, and takes credentials from the default chain (an EC2 instance
    * profile, or an ECS task role). When `HORIZON_S3_ENDPOINT` is set, path style defaults
    * to `true` for self-hosted stores.
    */
  def fromEnv: ConfigValue[Effect, S3Config] =
    (
      env("HORIZON_S3_BUCKET"),
      env("HORIZON_S3_REGION").default("garage"),
      env("HORIZON_S3_ENDPOINT").map(URI.create).option,
      credentials,
      env("HORIZON_S3_PATH_STYLE").as[Boolean].option,
      env("HORIZON_S3_RAW_UPLOAD_RETENTION_DAYS").as[Int].default(30)
    ).parTupled.flatMap { case (bucket, region, endpoint, creds, pathStyle, retentionDays) =>
      if bucket.trim.isEmpty then
        ConfigValue.failed(ConfigError("HORIZON_S3_BUCKET must not be empty"))
      else if retentionDays <= 0 then
        ConfigValue.failed(
          ConfigError(s"HORIZON_S3_RAW_UPLOAD_RETENTION_DAYS must be > 0, got $retentionDays")
        )
      else
        ConfigValue.default(
          S3Config(
            bucket = bucket,
            region = region,
            endpoint = endpoint,
            credentials = creds,
            pathStyle = defaultPathStyle(endpoint, pathStyle),
            rawUploadRetentionDays = retentionDays
          )
        )
    }

  private[objects] def defaultPathStyle(
      endpoint: Option[URI],
      configured: Option[Boolean]
  ): Boolean =
    configured.getOrElse(endpoint.isDefined)

  /** `(Option, Option).mapN` on `Option` itself only ever combines two `Some`s — one key
    * set without the other silently collapses to `None` ("no credentials configured")
    * instead of the half-configured pair it actually is, which would make Horizon start
    * up access-denied against S3 rather than failing fast at config load.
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

  /** The common case for a self-hosted store: an endpoint, a key pair, path style on. */
  def selfHosted(
      endpoint: URI,
      bucket: String,
      region: String,
      credentials: S3Credentials,
      rawUploadRetentionDays: Int = 30
  ): S3Config =
    S3Config(
      bucket = bucket,
      region = region,
      endpoint = Some(endpoint),
      credentials = Some(credentials),
      pathStyle = true,
      rawUploadRetentionDays = rawUploadRetentionDays
    )
}
