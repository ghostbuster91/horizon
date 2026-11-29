package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.{Deferred, IO, Ref, Resource}
import scodec.bits.ByteVector
import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite

import horizon.db.*
import horizon.git.{GitError, GitException, GitMirrors, GitSnapshot, MirrorRepo}
import horizon.objects.{ObjectKeys, ObjectStore, RawUploadRetention}
import horizon.scip.index.Fixtures

/** End to end: a worker claiming a real job, over a real database, with the real
  * aggregated index as the upload's bytes — the same fixture [[SnapshotIngestSuite]]
  * ingests directly. What's under test here is everything SnapshotIngest's own suite
  * does not exercise: reading the raw index back out of object storage as a stream,
  * opening the git mirror, and reporting the result onto the job row.
  *
  * Every test gets its own database, as in [[IngestJobsSuite]].
  */
object IngestWorkerSuite extends SimpleIOSuite {

  private val repo = RepoCoordinates(
    org = "acme",
    name = "common",
    cloneUrl = "git@ghe.example.com:acme/common.git",
    defaultBranch = "main",
    visibility = Visibility.Internal
  )

  private val commitSha            = "1" * 40
  private val rawIndex: ByteVector = ByteVector.view(Fixtures.bytes("java-common.index.scip"))

  test("runOnce claims the job, ingests the real index, and marks it ready") {
    for {
      harness        <- IngestHarness.create("worker_success")
      _              <- enqueue(harness, commitSha)
      claimed        <- run(harness, TestGitMirrors.always(GitHasEverything))
      documents      <- harness.count("document")
      jobStatus      <- harness.one(sql"SELECT status FROM ingest_job".query(text))
      snapshotStatus <- harness.one(sql"SELECT status FROM snapshot".query(text))
    } yield expect.all(claimed, documents == 26L, jobStatus == "ready", snapshotStatus == "ready")
  }

  test("runOnce on an empty queue does nothing") {
    for {
      harness <- IngestHarness.create("worker_empty")
      claimed <- run(harness, TestGitMirrors.always(GitHasEverything))
    } yield expect(!claimed)
  }

  test("a transient failure requeues the job with retry backoff") {
    for {
      harness  <- IngestHarness.create("worker_failure")
      _        <- enqueue(harness, "2" * 40)
      claimed  <- run(harness, TestGitMirrors.failing(RuntimeException("mirror unavailable")))
      status   <- harness.one(sql"SELECT status FROM ingest_job".query(text))
      error    <- harness.one(sql"SELECT last_error FROM ingest_job".query(text.opt))
      inFuture <- harness.one(sql"SELECT next_attempt_at > now() FROM ingest_job".query(bool))
    } yield expect.all(
      claimed,
      status == "queued",
      error.contains("mirror unavailable"),
      inFuture
    )
  }

  test("permanent failures fail immediately on the first attempt without retrying") {
    for {
      harness <- IngestHarness.create("worker_permanent")
      _       <- enqueue(harness, "3" * 40)
      claimed <- run(
                   harness,
                   TestGitMirrors.failing(
                     GitException(GitError.CommitNotFound("acme/common", "3" * 40))
                   )
                 )
      row <- harness.one(
               sql"SELECT status, attempts, last_error FROM ingest_job"
                 .query(text *: int4 *: text.opt)
             )
    } yield expect.all(
      claimed,
      row._1 == "failed",
      row._2 == 1,
      row._3.exists(_.contains("3" * 40))
    )
  }

  test("runOnce updates documents_ingested progress while the job is running") {
    for {
      harness        <- IngestHarness.create("worker_progress")
      _              <- enqueue(harness, "4" * 40)
      seenCalls      <- Ref.of[IO, Int](0)
      observedMidRun <- Ref.of[IO, Option[(String, Int)]](None)
      // One source text is stored per document (ADR 0014), so the 15th is mid-run.
      observing = ObservingObjectStore(
                    harness.objects,
                    key =>
                      IO.whenA(key.contains("/sources/")) {
                        seenCalls.updateAndGet(_ + 1).flatMap { n =>
                          IO.whenA(n == 15) {
                            harness
                              .one(
                                sql"SELECT status, documents_ingested FROM ingest_job"
                                  .query(text *: int4)
                              )
                              .flatMap(row => observedMidRun.set(Some(row)))
                          }
                        }
                      }
                  )
      claimed <- run(harness, TestGitMirrors.always(GitHasEverything), Some(observing))
      midRun  <- observedMidRun.get
      finalN  <- harness.one(sql"SELECT documents_ingested FROM ingest_job".query(int4))
    } yield expect.all(
      claimed,
      midRun.exists((status, count) => status == "running" && count >= 10),
      finalN == 26
    )
  }

  test("canceling runOnce releases the claimed job back to queued without burning an attempt") {
    for {
      harness    <- IngestHarness.create("worker_cancel")
      _          <- enqueue(harness, "5" * 40)
      started    <- Deferred[IO, Unit]
      blockingGit = new GitMirrors[IO] {
                      override def open(
                          repo: MirrorRepo,
                          commitSha: String
                      ): Resource[IO, GitSnapshot[IO]] =
                        Resource.eval(started.complete(()) *> IO.never)
                    }
      _ <- Sessions.pooled(harness.database.config).use { sessions =>
             val worker = IngestWorker.instance(sessions, harness.objects, blockingGit, "worker-1")
             for {
               fiber <- worker.runOnce.start
               _     <- started.get
               _     <- fiber.cancel
             } yield ()
           }
      row <- harness.one(
               sql"SELECT status, attempts, claimed_by FROM ingest_job"
                 .query(text *: int4 *: text.opt)
             )
    } yield expect.all(row._1 == "queued", row._2 == 0, row._3.isEmpty)
  }

  private def run(
      harness: IngestHarness,
      git: horizon.git.GitMirrors[IO],
      objects: Option[ObjectStore[IO]] = None
  ): IO[Boolean] =
    Sessions
      .pooled(harness.database.config)
      .use(sessions =>
        IngestWorker
          .instance(sessions, objects.getOrElse(harness.objects), git, "worker-1")
          .runOnce
      )

  private def enqueue(harness: IngestHarness, commitSha: String): IO[Unit] =
    Sessions.single(harness.database.config).use { session =>
      val uploads = IndexUploads.sql(session, harness.objects)
      for {
        created <- uploads.create(
                     repo,
                     commitSha,
                     "refs/heads/main",
                     SnapshotKind.BranchHead,
                     "scip-java",
                     rawIndex.size,
                     15.minutes
                   )
        key = ObjectKeys.rawUpload(RawUploadRetention.Expiring, created.id.value)
        _  <- harness.objects.put(key, rawIndex)
        _  <- uploads.finalize(created.id)
      } yield ()
    }
}
