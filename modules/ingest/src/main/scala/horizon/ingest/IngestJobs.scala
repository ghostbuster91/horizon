package horizon.ingest

import cats.effect.IO
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.db.*

/** The table spec §4 names outright: "the job queue is a Postgres table consumed with
  * `SELECT … FOR UPDATE SKIP LOCKED`." [[claim]] is that statement; [[markReady]] and
  * [[markFailed]] are the two ways a claimed job stops being `running`.
  *
  * No Kafka, no listener, no poll interval baked in here — a worker calls [[claim]] on
  * whatever cadence it likes, and an empty queue is just `None`.
  */
final class IngestJobs private (session: Session[IO]) {

  /** Claims the oldest `queued` job and marks it `running`, atomically.
    *
    * One statement, not a select followed by an update: a `SELECT … FOR UPDATE SKIP
    * LOCKED` that raced with another worker's commit in between would claim a job that
    * worker just finished. The CTE's row lock is held until the `UPDATE` that follows it
    * commits, so two workers calling this concurrently can never return the same job —
    * `SKIP LOCKED` is what makes the loser move on to the next row instead of blocking.
    */
  def claim(workerId: String): IO[Option[ClaimedJob]] =
    session.option(IngestJobsStatements.claim)(workerId)

  /** The visibility flip's counterpart for a job: once this commits, `ingestJob(id)`
    * (spec §6) reports `ready` and the snapshot it produced.
    */
  def markReady(job: IngestJobId, snapshot: SnapshotId, documentsIngested: Int): IO[Unit] =
    session.execute(IngestJobsStatements.markReady)((snapshot, documentsIngested, job)).void

  /** Requeues under `maxAttempts`, fails permanently at it.
    *
    * `job.attempts` is the count [[claim]] just incremented, so this needs no extra
    * read: the claim that is failing right now is the Nth one, and that number alone
    * decides whether there will be an `(N+1)`th.
    */
  def markFailed(job: ClaimedJob, error: Throwable, maxAttempts: Int): IO[Unit] = {
    val status = if job.attempts >= maxAttempts then JobStatus.Failed else JobStatus.Queued
    session.execute(IngestJobsStatements.markFailed)((status, describe(error), job.id)).void
  }

  private def describe(failure: Throwable): String =
    Option(failure.getMessage).getOrElse(failure.getClass.getName)
}

object IngestJobs {
  def sql(session: Session[IO]): IngestJobs = new IngestJobs(session)
}

/** A job just claimed: its own id, the upload it is for, and how many times (including
  * this one) a worker has now picked it up.
  */
final case class ClaimedJob(id: IngestJobId, uploadId: UploadId, attempts: Int)

private object IngestJobsStatements {

  private val claimDecoder: Decoder[ClaimedJob] =
    (Codecs.ingestJobId *: Codecs.uploadId *: int4).map { case (id, uploadId, attempts) =>
      ClaimedJob(id, uploadId, attempts)
    }

  val claim: Query[String, ClaimedJob] =
    sql"""WITH next AS (
            SELECT id FROM ingest_job
             WHERE status = 'queued'
             ORDER BY created_at
             FOR UPDATE SKIP LOCKED
             LIMIT 1
          )
          UPDATE ingest_job
             SET status = 'running', claimed_by = $text, claimed_at = now(),
                 attempts = attempts + 1, updated_at = now()
            FROM next
           WHERE ingest_job.id = next.id
          RETURNING ingest_job.id, ingest_job.upload_id, ingest_job.attempts""".query(claimDecoder)

  val markReady: Command[(SnapshotId, Int, IngestJobId)] =
    sql"""UPDATE ingest_job
             SET status = 'ready', snapshot_id = ${Codecs.snapshotId}, documents_ingested = $int4,
                 updated_at = now()
           WHERE id = ${Codecs.ingestJobId}""".command

  val markFailed: Command[(JobStatus, String, IngestJobId)] =
    sql"""UPDATE ingest_job
             SET status = ${Codecs.jobStatus}, last_error = $text, updated_at = now()
           WHERE id = ${Codecs.ingestJobId}""".command
}
