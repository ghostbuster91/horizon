package horizon.ingest

import java.util.UUID

import scala.concurrent.duration.*

import cats.effect.{IO, Ref, Resource}
import scodec.bits.ByteVector
import weaver.SimpleIOSuite

import horizon.db.*
import horizon.objects.{ObjectKeys, RawUploadRetention}

/** `createIndexUpload` and `finalizeIndexUpload`, against a real database and the
  * in-memory object store — the two things [[IndexUploads]] actually decides between
  * ("is this upload complete?") are read from both.
  *
  * Every test gets its own database: these mutate `index_upload` and `ingest_job`, and
  * a shared one would make "the queue starts empty" a race against whichever test ran
  * first rather than a property of [[IndexUploads.create]].
  */
object IndexUploadsSuite extends SimpleIOSuite {

  private val repo = RepoCoordinates(
    org = "acme",
    name = "widgets",
    defaultBranch = "main",
    visibility = Visibility.Internal
  )

  private val ttl = 15.minutes

  private val bytes = ByteVector.encodeUtf8("hello").getOrElse(unexpected("could not encode"))

  test(
    "branch_head uploads key under the expiring prefix, release uploads under the permanent one"
  ) {
    for {
      harness <- IngestHarness.create("uploads_retention")
      created <-
        withUploads(harness)(
          _.create(repo, "1" * 40, "refs/heads/main", SnapshotKind.BranchHead, "scip-java", 10, ttl)
        )
      released <-
        withUploads(harness)(
          _.create(repo, "2" * 40, "refs/tags/v1", SnapshotKind.Release, "scip-java", 10, ttl)
        )
    } yield expect.all(
      created.presigned.url.contains(ObjectKeys.rawUploadPrefix(RawUploadRetention.Expiring)),
      released.presigned.url.contains(ObjectKeys.rawUploadPrefix(RawUploadRetention.Permanent))
    )
  }

  test("finalize before anything is PUT reports that it was never uploaded") {
    for {
      harness <- IngestHarness.create("uploads_missing")
      created <-
        withUploads(harness)(
          _.create(repo, "3" * 40, "refs/heads/main", SnapshotKind.BranchHead, "scip-java", 5, ttl)
        )
      result <- withUploads(harness)(_.finalize(created.id))
    } yield expect(result == Left(FinalizeError.NotUploaded))
  }

  test("a size mismatch is reported rather than silently finalized") {
    for {
      harness <- IngestHarness.create("uploads_mismatch")
      created <- withUploads(harness)(
                   _.create(
                     repo,
                     "4" * 40,
                     "refs/heads/main",
                     SnapshotKind.BranchHead,
                     "scip-java",
                     999,
                     ttl
                   )
                 )
      key     = ObjectKeys.rawUpload(RawUploadRetention.Expiring, created.id.value)
      _      <- harness.objects.put(key, bytes)
      result <- withUploads(harness)(_.finalize(created.id))
    } yield expect(result == Left(FinalizeError.SizeMismatch(declared = 999, actual = bytes.size)))
  }

  test("finalize enqueues exactly one job, and a retry returns the same one") {
    for {
      harness <- IngestHarness.create("uploads_finalize")
      created <- withUploads(harness)(
                   _.create(
                     repo,
                     "5" * 40,
                     "refs/heads/main",
                     SnapshotKind.BranchHead,
                     "scip-java",
                     bytes.size,
                     ttl
                   )
                 )
      key     = ObjectKeys.rawUpload(RawUploadRetention.Expiring, created.id.value)
      _      <- harness.objects.put(key, bytes)
      first  <- withUploads(harness)(_.finalize(created.id))
      second <- withUploads(harness)(_.finalize(created.id))
      jobs   <- harness.count("ingest_job")
    } yield expect.all(first.isRight, first == second, jobs == 1L)
  }

  test("finalize on an id nobody created reports UploadNotFound") {
    for {
      harness <- IngestHarness.create("uploads_unknown")
      result  <- withUploads(harness)(_.finalize(UploadId(UUID.randomUUID())))
    } yield expect(result == Left(FinalizeError.UploadNotFound))
  }

  test("finalize releases the database session before calling object storage stat") {
    for {
      harness  <- IngestHarness.create("uploads_stat_no_db")
      active   <- Ref.of[IO, Int](0)
      observed <- Ref.of[IO, List[Int]](Nil)
      objects   = ObservingObjectStore(
                  harness.objects,
                  onStat = _ => active.get.flatMap(n => observed.update(_ :+ n))
                )
      res <- Sessions.single(harness.database.config).use { session =>
               val tracked =
                 Resource.make(active.update(_ + 1).as(session))(_ => active.update(_ - 1))
               val uploads = IndexUploads.instance(tracked, objects)
               for {
                 created <- uploads.create(
                              repo,
                              "6" * 40,
                              "refs/heads/main",
                              SnapshotKind.BranchHead,
                              "scip-java",
                              bytes.size,
                              ttl
                            )
                 key     = ObjectKeys.rawUpload(RawUploadRetention.Expiring, created.id.value)
                 _      <- harness.objects.put(key, bytes)
                 result <- uploads.finalize(created.id)
               } yield result
             }
      during <- observed.get
    } yield expect.all(res.isRight, during == List(0))
  }

  private def withUploads[A](
      harness: IngestHarness
  )(use: IndexUploads => cats.effect.IO[A]): cats.effect.IO[A] =
    Sessions
      .single(harness.database.config)
      .use(session => use(IndexUploads.sql(session, harness.objects)))
}
