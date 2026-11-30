package horizon.objects

import scala.jdk.CollectionConverters.*

import cats.effect.IO
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.*

/** Makes the bucket exist and gives it the retention rule spec §3 asks for.
  *
  * Separate from [[S3ObjectStore]] for the same reason `Migrations` is separate from
  * `Sessions`: this runs once at deploy or startup, it needs privileges the request path
  * does not, and nothing about reading or writing an object depends on having run it.
  *
  * Idempotent in both steps — creating a bucket that exists is accepted, and the
  * lifecycle rule replaces only its own earlier version — so this is safe to run on every
  * boot, which is the only way it reliably runs at all.
  *
  * Optional in a deployment: where the bucket is managed elsewhere (Terraform, say), the
  * worker skips this (`HORIZON_S3_PROVISION_BUCKET=false`) and needs no bucket-level
  * permissions; the operator then sets the rule [[applyLifecycle]] describes.
  */
object Buckets {

  /** The rule's id, which is also its identity: a `put` with the same id replaces the
    * rule rather than adding a second one that says something different.
    */
  val RawUploadRuleId: String = "horizon-expire-raw-uploads"

  def provision(config: S3Config): IO[Unit] =
    S3Clients.client(config).use { client =>
      ensureBucket(client, config) *> applyLifecycle(client, config)
    }

  /** Creates the bucket, accepting that it is already there.
    *
    * Create-and-accept rather than head-then-create: one round trip, and no window in
    * which two starting replicas both decide to create it.
    */
  private def ensureBucket(client: S3Client, config: S3Config): IO[Unit] =
    IO.blocking {
      val _ = client.createBucket(createRequest(config))
    }.recover {
      case _: BucketAlreadyOwnedByYouException => ()
      // Someone else owns a bucket by this name. On real S3 that is a global-namespace
      // collision and a configuration error; it is not something to retry, but it is also
      // not this function's business to decide — the next call will fail with AccessDenied
      // and say so.
      case _: BucketAlreadyExistsException => ()
    }

  /** AWS creates a bucket in `us-east-1` unless told otherwise, and refuses a request to
    * any other region's endpoint that does not name that region; naming `us-east-1`
    * itself is refused too. A self-hosted store checks the name against its own region,
    * which is what [[S3Config.region]] already has to match for signing.
    */
  private def createRequest(config: S3Config): CreateBucketRequest = {
    val builder = CreateBucketRequest.builder().bucket(config.bucket)
    if config.region == "us-east-1" then builder.build()
    else
      builder
        .createBucketConfiguration(
          CreateBucketConfiguration.builder().locationConstraint(config.region).build()
        )
        .build()
  }

  /** Expires raw branch-head uploads after [[S3Config.rawUploadRetentionDays]] (spec §3).
    *
    * A bucket rule rather than our own sweeper, because this is the one retention rule in
    * the system that is purely a function of age — every other one (which snapshots to
    * keep, when a release becomes droppable) is a question about rows and has to be ours.
    * The permanent prefix is deliberately not covered by any rule.
    *
    * S3 has no call to put one rule: a put replaces the bucket's whole configuration. So
    * the rules already there are read back and kept, minus an earlier version of this one,
    * since an operator's own rules (aborting incomplete multipart uploads, say) are not
    * Horizon's to delete.
    */
  private def applyLifecycle(client: S3Client, config: S3Config): IO[Unit] =
    currentRules(client, config).flatMap(existing =>
      IO.blocking {
        val rule = LifecycleRule
          .builder()
          .id(RawUploadRuleId)
          .status(ExpirationStatus.ENABLED)
          .filter(
            LifecycleRuleFilter
              .builder()
              .prefix(ObjectKeys.rawUploadPrefix(RawUploadRetention.Expiring))
              .build()
          )
          .expiration(LifecycleExpiration.builder().days(config.rawUploadRetentionDays).build())
          .build()

        val others = existing.filterNot(_.id == RawUploadRuleId)
        val _      = client.putBucketLifecycleConfiguration(
          PutBucketLifecycleConfigurationRequest
            .builder()
            .bucket(config.bucket)
            .lifecycleConfiguration(
              BucketLifecycleConfiguration.builder().rules((others :+ rule).asJava).build()
            )
            .build()
        )
      }
    )

  /** A bucket that has never had a lifecycle configuration answers with an error rather
    * than an empty one.
    */
  private def currentRules(client: S3Client, config: S3Config): IO[List[LifecycleRule]] =
    IO.blocking(
      client
        .getBucketLifecycleConfiguration(
          GetBucketLifecycleConfigurationRequest.builder().bucket(config.bucket).build()
        )
        .rules
        .asScala
        .toList
    ).recover {
      case missing: S3Exception
          if Option(missing.awsErrorDetails).exists(
            _.errorCode == "NoSuchLifecycleConfiguration"
          ) =>
        Nil
    }

  /** The rules the bucket currently has, for a test and for an operator asking what is
    * actually configured — as `(id, prefix, days)`, so nothing outside this module has to
    * name an SDK type.
    */
  def lifecycleRules(config: S3Config): IO[List[(String, String, Option[Int])]] =
    S3Clients.client(config).use { client =>
      IO.blocking {
        client
          .getBucketLifecycleConfiguration(
            GetBucketLifecycleConfigurationRequest.builder().bucket(config.bucket).build()
          )
          .rules
          .asScala
          .map(rule =>
            (
              rule.id,
              Option(rule.filter).flatMap(filter => Option(filter.prefix)).getOrElse(""),
              Option(rule.expiration).flatMap(expiration => Option(expiration.days)).map(_.intValue)
            )
          )
          .toList
      }
    }
}
