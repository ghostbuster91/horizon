package horizon.objects

import java.io.{IOException, InputStream}
import java.time.Duration

import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fs2.{Chunk, Stream}
import scodec.bits.ByteVector
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.*
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest

/** [[ObjectStore]] over anything that speaks S3 (spec §3).
  *
  * Every call is a blocking SDK call on the blocking pool, and every SDK failure becomes an
  * [[ObjectStoreException]] — so a caller never has to know what an `SdkException` is, and
  * a missing object is distinguishable from a store that is down. The distinction is the
  * point: one fails a job, the other requeues it.
  */
final class S3ObjectStore private (
    config: S3Config,
    client: S3Client,
    presigner: S3Presigner,
    listPageSize: Int,
    deleteBatchSize: Int,
    maxGetBytes: Int
) extends ObjectStore[IO] {

  override def uriOf(key: String): ObjectUri = ObjectUri(config.bucket, key)

  override def put(key: String, bytes: ByteVector): IO[ObjectUri] =
    IO.blocking {
      val _ = client.putObject(
        PutObjectRequest.builder().bucket(config.bucket).key(key).build(),
        // The request body carries the length, so there is no need to declare it twice —
        // and no chance of the two disagreeing.
        RequestBody.fromBytes(bytes.toArray)
      )
      // A write has no "not found" case of its own: an absent bucket means the store was
      // never provisioned, which is the same kind of problem as the store being down.
    }.as(uriOf(key))
      .adaptError(unavailable)

  override def get(uri: ObjectUri): IO[ByteVector] =
    IO.blocking {
      val response = client.getObject(getRequest(uri))
      // Cap single-shot reads: `get` is for bounded Tier 2 blobs/sources (raw indexes use
      // streaming `read`), so an unexpectedly huge object cannot OOM the API server.
      try {
        val declared = Option(response.response().contentLength()).map(_.longValue)
        if (declared.exists(_ > maxGetBytes.toLong))
          throw ObjectStoreException(
            ObjectStoreError.Unavailable(
              s"object ${uri.render} is ${declared.get} bytes, over the $maxGetBytes limit"
            )
          )
        val bytes = response.readNBytes(maxGetBytes + 1)
        if (bytes.length > maxGetBytes)
          throw ObjectStoreException(
            ObjectStoreError.Unavailable(
              s"object ${uri.render} exceeds the $maxGetBytes-byte read limit"
            )
          )
        ByteVector.view(bytes)
      } finally response.close()
    }.adaptError(failing(uri))

  override def read(uri: ObjectUri): Stream[IO, Byte] =
    fs2.io
      .readInputStream(
        IO.blocking(client.getObject(streamingGetRequest(uri)))
          .widen[InputStream]
          .adaptError(failing(uri)),
        S3ObjectStore.ReadChunkSize,
        closeAfterUse = true
      )
      // Mid-stream TCP drops surface from `InputStream.read` as plain `IOException`s after
      // `getObject` has already returned headers — adapt errors on the stream itself too so
      // callers see `ObjectStoreException(Unavailable(...))` consistently.
      .adaptError(failing(uri))

  override def stat(key: String): IO[Option[StoredObject]] =
    IO.blocking(
      client.headObject(HeadObjectRequest.builder().bucket(config.bucket).key(key).build())
    ).map(response =>
      Some(
        StoredObject(
          sizeBytes = response.contentLength().longValue,
          eTag = response.eTag(),
          lastModified = response.lastModified()
        )
      )
    )
      // Absent is an answer here, not a failure: this *is* the existence check.
      .recover { case failure if isMissing(failure) => None }
      .adaptError(unavailable)

  override def presignPut(key: String, expiresIn: FiniteDuration): IO[PresignedUpload] =
    IO.blocking {
      val signed = presigner.presignPutObject(
        PutObjectPresignRequest
          .builder()
          .signatureDuration(Duration.ofNanos(expiresIn.toNanos))
          .putObjectRequest(PutObjectRequest.builder().bucket(config.bucket).key(key).build())
          .build()
      )
      PresignedUpload(
        url = signed.url.toString,
        expiresAt = signed.expiration,
        requiredHeaders = signed.signedHeaders.asScala.view.mapValues(_.asScala.toList).toMap
      )
    }.adaptError(unavailable)

  /** Lists, then deletes in batches, as one stream.
    *
    * Streamed rather than collected because a snapshot of a large repository has one object
    * per source file, and "how many" is not known until the listing ends. Deleting as the
    * pages arrive also means an interrupted GC has made progress rather than none.
    */
  override def deletePrefix(prefix: String): IO[Int] =
    keysUnder(prefix).chunkN(deleteBatchSize).evalMap(deleteBatch).compile.foldMonoid

  override def delete(keys: List[String]): IO[Int] =
    Stream.emits(keys).chunkN(deleteBatchSize).evalMap(deleteBatch).compile.foldMonoid

  private def keysUnder(prefix: String): Stream[IO, String] =
    Stream
      .unfoldLoopEval(Option.empty[String])(token =>
        page(prefix, token).map((keys, next) => (keys, next.map(Some(_))))
      )
      .flatMap(Stream.emits)

  private def page(prefix: String, token: Option[String]): IO[(List[String], Option[String])] =
    IO.blocking {
      val request = ListObjectsV2Request
        .builder()
        .bucket(config.bucket)
        .prefix(prefix)
        .maxKeys(listPageSize)
      val response = client.listObjectsV2(token.fold(request)(request.continuationToken).build())
      val next     =
        if (response.isTruncated) Option(response.nextContinuationToken).filter(_.nonEmpty)
        else None
      (response.contents.asScala.map(_.key).toList, next)
    }.adaptError(unavailable)

  private def deleteBatch(keys: Chunk[String]): IO[Int] =
    if (keys.isEmpty) IO.pure(0)
    else
      IO.blocking {
        val identifiers = keys.map(key => ObjectIdentifier.builder().key(key).build()).toList
        val response    = client.deleteObjects(
          DeleteObjectsRequest
            .builder()
            .bucket(config.bucket)
            .delete(Delete.builder().objects(identifiers.asJava).build())
            .build()
        )
        // A partial failure is a 200 with per-key errors in the body, which is the one
        // place in this file where ignoring the response would silently leave data behind.
        if (!response.errors.isEmpty) {
          val detail = response.errors.asScala.map(error => s"${error.key}: ${error.message}")
          throw ObjectStoreException(
            ObjectStoreError.Unavailable(s"could not delete ${detail.mkString(", ")}")
          )
        }
        response.deleted.size
      }.adaptError(unavailable)

  private def getRequest(uri: ObjectUri): GetObjectRequest =
    // The bucket comes from the URI, not from the config: a row written before a bucket
    // rename still points at the old one, and reading it back has to keep working.
    GetObjectRequest.builder().bucket(uri.bucket).key(uri.key).build()

  /** Raw uploaded `index.scip` files can be hundreds of megabytes and legitimately take
    * longer than the client's 60s short-request `apiCallTimeout` to stream end-to-end.
    */
  private def streamingGetRequest(uri: ObjectUri): GetObjectRequest =
    GetObjectRequest
      .builder()
      .bucket(uri.bucket)
      .key(uri.key)
      .overrideConfiguration(S3ObjectStore.StreamingReadOverride)
      .build()

  /** The status code rather than the exception type.
    *
    * The SDK has a dedicated `NoSuchKeyException`, but it only arrives when the server
    * sent an error body the SDK could deserialize — and a 404 to a HEAD has no body at
    * all, by definition. The code is the thing that is always there.
    */
  private def isMissing(failure: Throwable): Boolean = failure match {
    case failure: S3Exception => failure.statusCode == 404
    case _                    => false
  }

  /** `NoSuchKeyException` and `NoSuchBucketException` are both AWS's actual XML error
    * codes, parsed by the SDK from the response body (Garage replicates the same codes,
    * which is what lets this work against a non-AWS server at all) — typed exceptions
    * rather than a bare status code, unlike [[isMissing]] below, which `stat`'s HEAD
    * request has to fall back to because a HEAD response carries no body to parse a code
    * out of.
    */
  private def failing(uri: ObjectUri): PartialFunction[Throwable, Throwable] = {
    case _: NoSuchKeyException    => ObjectStoreException(ObjectStoreError.NotFound(uri.render))
    case _: NoSuchBucketException =>
      ObjectStoreException(ObjectStoreError.BucketNotFound(uri.bucket))
    case failure if isMissing(failure) =>
      ObjectStoreException(ObjectStoreError.NotFound(uri.render))
    case failure: SdkException => unavailableFor(failure)
    case failure: IOException  => unavailableFor(failure)
  }

  private val unavailable: PartialFunction[Throwable, Throwable] = {
    case failure: SdkException => unavailableFor(failure)
    case failure: IOException  => unavailableFor(failure)
  }

  private def unavailableFor(failure: Throwable): ObjectStoreException =
    ObjectStoreException(
      ObjectStoreError.Unavailable(Option(failure.getMessage).getOrElse(failure.getClass.getName))
    )
}

object S3ObjectStore {

  /** S3 caps both a listing page and a bulk delete at 1000 keys. */
  private val PageSize: Int = 1000

  private val ReadChunkSize: Int = 64 * 1024

  /** Ceiling on a single-shot [[ObjectStore.get]] read. Occurrence blobs and source texts
    * are capped at 64 MiB uncompressed; 68 MiB leaves room for an incompressible zstd frame
    * while preventing an unexpected multi-GB object from OOMing the API server.
    */
  val MaxGetBytes: Int = 68 * 1024 * 1024

  private val StreamingReadOverride: AwsRequestOverrideConfiguration =
    AwsRequestOverrideConfiguration
      .builder()
      .apiCallTimeout(Duration.ofMinutes(15))
      .apiCallAttemptTimeout(Duration.ofMinutes(15))
      .build()

  def instance(config: S3Config): Resource[IO, ObjectStore[IO]] =
    withBatching(config, PageSize, PageSize)

  /** Same store with smaller pages, so the multi-page delete path can be tested without
    * writing a thousand objects. Not public: the sizes are S3's limits, not a tuning knob.
    */
  private[objects] def withBatching(
      config: S3Config,
      listPageSize: Int,
      deleteBatchSize: Int,
      maxGetBytes: Int = MaxGetBytes
  ): Resource[IO, ObjectStore[IO]] =
    for {
      client    <- S3Clients.client(config)
      presigner <- S3Clients.presigner(config)
    } yield S3ObjectStore(config, client, presigner, listPageSize, deleteBatchSize, maxGetBytes)
}
