package horizon.objects

import java.time.Duration

import cats.effect.{IO, Resource}
import software.amazon.awssdk.auth.credentials.{
  AwsBasicCredentials,
  AwsCredentialsProvider,
  DefaultCredentialsProvider,
  StaticCredentialsProvider
}
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.{S3Client, S3Configuration}

/** The AWS SDK clients, configured once.
  *
  * The SDK's *synchronous* client, driven from `IO.blocking`. The asynchronous one would
  * mean bridging reactive-streams `Publisher`s into fs2 and adding Netty to the
  * dependencies, in exchange for parallelism that a blocking pool already provides — and
  * the sync client hands back an `InputStream`, which is what `fs2.io.readInputStream`
  * wants and what the index reader consumes. The rest of this codebase drives JGit and
  * Flyway exactly the same way.
  */
private[objects] object S3Clients {

  /** Every blocking SDK call runs on the blocking pool (see the class doc above), but the
    * pool itself has no notion of "this call is taking too long" — without these, a
    * network partition or a wedged self-hosted server hangs the calling fiber, and
    * therefore the blocking-pool thread, forever. `apiCallTimeout` bounds one logical
    * operation including its retries; `apiCallAttemptTimeout` bounds a single attempt
    * within it.
    */
  private val overrideConfiguration: ClientOverrideConfiguration =
    ClientOverrideConfiguration
      .builder()
      .apiCallTimeout(Duration.ofSeconds(60))
      .apiCallAttemptTimeout(Duration.ofSeconds(20))
      .build()

  def client(config: S3Config): Resource[IO, S3Client] =
    Resource.fromAutoCloseable(IO.blocking {
      val builder = S3Client
        .builder()
        .region(Region.of(config.region))
        .credentialsProvider(credentials(config))
        .forcePathStyle(config.pathStyle)
        .overrideConfiguration(overrideConfiguration)
        // Since SDK 2.30 the default is to add a CRC32 checksum to every upload, sent as
        // an aws-chunked trailer. Real S3 wants it; an S3-compatible server may not
        // implement that framing, and it is pure overhead for objects we already hash
        // ourselves. `WHEN_REQUIRED` sends one only where the API demands it.
        .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
      config.endpoint.fold(builder)(builder.endpointOverride).build()
    })

  /** Presigning needs its own object, and it is not free to build — the SDK's own advice
    * is one per application.
    */
  def presigner(config: S3Config): Resource[IO, S3Presigner] =
    Resource.fromAutoCloseable(IO.blocking {
      val builder = S3Presigner
        .builder()
        .region(Region.of(config.region))
        .credentialsProvider(credentials(config))
        // Path style has to be set here too: the presigner builds the URL itself and does
        // not see the client's configuration.
        .serviceConfiguration(
          S3Configuration.builder().pathStyleAccessEnabled(config.pathStyle).build()
        )
      config.endpoint.fold(builder)(builder.endpointOverride).build()
    })

  private def credentials(config: S3Config): AwsCredentialsProvider =
    config.credentials.fold(DefaultCredentialsProvider.builder().build()) { static =>
      StaticCredentialsProvider.create(
        AwsBasicCredentials.create(static.accessKeyId, static.secretAccessKey)
      )
    }
}
