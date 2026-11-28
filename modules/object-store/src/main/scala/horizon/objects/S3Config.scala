package horizon.objects

import java.net.URI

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
