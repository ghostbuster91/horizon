package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.IO
import scodec.bits.ByteVector
import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite

import horizon.db.*
import horizon.objects.{ObjectKeys, RawUploadRetention}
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

  test("a git mirror that cannot open the commit fails the job without losing it") {
    for {
      harness <- IngestHarness.create("worker_failure")
      _       <- enqueue(harness, "2" * 40)
      claimed <- run(harness, TestGitMirrors.failing(RuntimeException("mirror unavailable")))
      status  <- harness.one(sql"SELECT status FROM ingest_job".query(text))
      error   <- harness.one(sql"SELECT last_error FROM ingest_job".query(text.opt))
    } yield expect.all(
      claimed,
      // Requeued, not permanently failed: one failure is well under the default
      // `maxAttempts`, and a dead worker must not cost a job its retries.
      status == "queued",
      error.contains("mirror unavailable")
    )
  }

  private def run(harness: IngestHarness, git: horizon.git.GitMirrors[IO]): IO[Boolean] =
    Sessions
      .pooled(harness.database.config)
      .use(sessions => IngestWorker.instance(sessions, harness.objects, git, "worker-1").runOnce)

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
