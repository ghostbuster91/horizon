package horizon.ingest

import cats.effect.{IO, Resource}
import fs2.io.toInputStreamResource
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.db.{Codecs, SnapshotId}
import horizon.git.{GitMirrors, MirrorRepo}
import horizon.objects.ObjectStore
import horizon.scip.RepoId
import horizon.scip.index.ScipIndexReader

/** The worker half of spec §4 step 2: claim a job, turn its upload into a snapshot, and
  * report back. Everything the claim needs to *do* that — the git mirror, object
  * storage, the database — arrives as the same interfaces ingest's own tests use, so
  * this class owns no I/O decision [[SnapshotIngest]] doesn't already own.
  */
trait IngestWorker[F[_]] {

  /** Claims one job and runs it to completion, or does nothing.
    *
    * `true` iff a job was claimed — whether it then succeeded or failed — so a caller
    * polling in a loop knows whether to look again immediately or to back off.
    */
  def runOnce: F[Boolean]
}

object IngestWorker {

  /** `instance`, not `apply`: this is the implementation a binary's `worker` role
    * constructs once at startup (spec §4).
    *
    * `maxAttempts` bounds [[IngestJobs.markFailed]]'s retry: a job that fails this many
    * times in a row is almost certainly failing on its own bytes, not on contention for
    * a lock or a git fetch, so retrying it forever would just keep a dead job warm.
    */
  def instance(
      sessions: Resource[IO, Session[IO]],
      objects: ObjectStore[IO],
      git: GitMirrors[IO],
      workerId: String,
      maxAttempts: Int = 5
  ): IngestWorker[IO] = new Instance(sessions, objects, git, workerId, maxAttempts)

  private final class Instance(
      sessions: Resource[IO, Session[IO]],
      objects: ObjectStore[IO],
      git: GitMirrors[IO],
      workerId: String,
      maxAttempts: Int
  ) extends IngestWorker[IO] {

    private val ingest = SnapshotIngest.instance(sessions, objects)

    override def runOnce: IO[Boolean] =
      sessions.use(session => IngestJobs.sql(session).claim(workerId)).flatMap {
        case None          => IO.pure(false)
        case Some(claimed) => process(claimed).as(true)
      }

    /** Runs the job and always lands it in `ready` or `queued`/`failed` — never leaves
      * it `running`, which is what would make a crashed worker's job unclaimable
      * forever.
      */
    private def process(claimed: ClaimedJob): IO[Unit] =
      runJob(claimed).attempt.flatMap {
        case Right((upload, toolName, summary)) => complete(claimed, upload, toolName, summary)
        case Left(error)                        => fail(claimed, error)
      }

    private def runJob(claimed: ClaimedJob): IO[(UploadRow, String, IngestSummary)] =
      for {
        upload <- sessions.use(session => IndexUploads.sql(session, objects).load(claimed.uploadId))
        result <- ingestUpload(upload)
      } yield result

    /** Opens the git mirror first and the S3 index stream second.
      *
      * Both are resources the job needs, but only one of them is slow to acquire: opening
      * the mirror can mean a clone or a fetch, while the index stream is read continuously
      * once [[ScipIndexReader]] starts walking it. Opening the stream first would hold a
      * pooled S3 connection idle for however long the mirror takes, for no reason — it
      * never touches `source` or anything derived from it.
      *
      * Streaming straight out of object storage — never a `ByteVector` — is the whole
      * point of [[ScipIndexReader]]'s streaming walk (spec §4): peak memory must scale
      * with the largest document, not with a hundreds-of-megabyte upload held whole first.
      */
    private def ingestUpload(upload: UploadRow): IO[(UploadRow, String, IngestSummary)] = {
      val mirror = MirrorRepo(upload.repo.org, upload.repo.name, upload.repo.cloneUrl)
      git.open(mirror, upload.commitSha).use { snapshot =>
        toInputStreamResource(objects.read(objects.uriOf(upload.objectKey))).use { in =>
          for {
            source <- ScipIndexReader.open(in)
            request =
              SnapshotRequest(
                upload.repo,
                upload.commitSha,
                upload.ref,
                upload.kind,
                source.metadata
              )
            summary <- ingest.run(request, snapshot, source.documents)
          } yield (upload, source.metadata.tool.name, summary)
        }
      }
    }

    /** The snapshot id isn't a return value of [[SnapshotIngest.run]] — it names a row
      * ingest wrote under the hood — so this reads it back by the same key that made it
      * unique in the first place (spec §4 item 5) rather than widening that class's
      * result for one caller.
      */
    private def complete(
        claimed: ClaimedJob,
        upload: UploadRow,
        toolName: String,
        summary: IngestSummary
    ): IO[Unit] =
      sessions.use { session =>
        for {
          snapshot <- session.unique(WorkerStatements.snapshotIdOf)(
                        (upload.repoId, upload.commitSha, toolName)
                      )
          _ <- IngestJobs.sql(session).markReady(claimed.id, snapshot, summary.documents)
        } yield ()
      }

    private def fail(claimed: ClaimedJob, error: Throwable): IO[Unit] =
      sessions.use(session => IngestJobs.sql(session).markFailed(claimed, error, maxAttempts))
  }
}

private object WorkerStatements {

  val snapshotIdOf: Query[(RepoId, String, String), SnapshotId] =
    sql"""SELECT id FROM snapshot
           WHERE repo_id = ${Codecs.repoId} AND commit_sha = $text AND tool_name = $text"""
      .query(Codecs.snapshotId)
}
