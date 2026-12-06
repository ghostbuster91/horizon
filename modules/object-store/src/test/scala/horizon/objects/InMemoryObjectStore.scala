package horizon.objects

import java.time.Instant

import scala.concurrent.duration.FiniteDuration

import cats.effect.{IO, Ref}
import fs2.{Chunk, Stream}
import scodec.bits.ByteVector

/** An [[ObjectStore]] in a `Ref`.
  *
  * For the tests of code that *uses* object storage — chiefly ingest, which asserts what
  * the write path records and needs no bucket to do it. It lives here, next to the
  * interface and beside the suites that run against a real server, because that is what
  * keeps the two from drifting: a method added to [[ObjectStore]] stops compiling here.
  *
  * It is not a substitute for [[S3ObjectStoreSuite]] and does not try to be. Nothing in a
  * `Map` can tell you whether a presigned URL is signed correctly.
  */
final class InMemoryObjectStore private (
    bucket: String,
    state: Ref[IO, Map[String, (ByteVector, Instant)]]
) extends ObjectStore[IO] {

  override def uriOf(key: String): ObjectUri = ObjectUri(bucket, key)

  override def put(key: String, bytes: ByteVector): IO[ObjectUri] =
    IO.realTimeInstant
      .flatMap(now => state.update(_.updated(key, (bytes, now))))
      .as(uriOf(key))

  override def get(uri: ObjectUri): IO[ByteVector] =
    state.get.flatMap { stored =>
      IO.fromOption(stored.get(uri.key).map((bytes, _) => bytes))(
        ObjectStoreException(ObjectStoreError.NotFound(uri.render))
      )
    }

  override def read(uri: ObjectUri): Stream[IO, Byte] =
    Stream.eval(get(uri)).flatMap(bytes => Stream.chunk(Chunk.byteVector(bytes)))

  override def stat(key: String): IO[Option[StoredObject]] =
    state.get.map(_.get(key).map { (bytes, written) =>
      // An etag is "some opaque string that changes with the content", which is all any
      // caller may assume of a real one.
      StoredObject(bytes.size, bytes.digest("MD5").toHex, written)
    })

  override def presignPut(key: String, expiresIn: FiniteDuration): IO[PresignedUpload] =
    IO.realTimeInstant.map(now =>
      PresignedUpload(
        // Deliberately not an http URL: nothing can upload to this store, and a test that
        // tries should fail at the connection rather than appear to work.
        url = s"memory://$bucket/$key",
        expiresAt = now.plusNanos(expiresIn.toNanos),
        requiredHeaders = Map.empty
      )
    )

  override def deletePrefix(prefix: String): IO[Int] =
    state.modify { stored =>
      val (removed, kept) = stored.partition((key, _) => key.startsWith(prefix))
      (kept, removed.size)
    }

  override def delete(keys: List[String]): IO[Int] = {
    val doomed = keys.toSet
    state.modify { stored =>
      val (removed, kept) = stored.partition((key, _) => doomed.contains(key))
      (kept, removed.size)
    }
  }

  /** Every key, for a test that wants to assert what was written rather than read it. */
  def keys: IO[Vector[String]] = state.get.map(_.keys.toVector.sorted)
}

object InMemoryObjectStore {

  def create: IO[InMemoryObjectStore] = create("horizon-test")

  def create(bucket: String): IO[InMemoryObjectStore] =
    Ref.of[IO, Map[String, (ByteVector, Instant)]](Map.empty).map(InMemoryObjectStore(bucket, _))

  /** [[create]] for a suite's field, built where no `IO` runs yet: allocating a `Ref` needs
    * no runtime, so a suite need not supply one just to run [[create]].
    */
  def unsafeCreate: InMemoryObjectStore =
    InMemoryObjectStore(
      "horizon-test",
      Ref.unsafe[IO, Map[String, (ByteVector, Instant)]](Map.empty)
    )
}
