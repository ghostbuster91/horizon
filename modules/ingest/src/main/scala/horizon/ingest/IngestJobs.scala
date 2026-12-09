package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.IO
import skunk.*
import skunk.codec.all.*
import skunk.data.Completion
import skunk.implicits.*

import horizon.db.*

/** The table spec §4 names outright: "the job queue is a Postgres table consumed with
  * `SELECT … FOR UPDATE SKIP LOCKED`." [[claim]] is that statement; [[markReady]],
  * [[markFailed]], [[release]], [[defer]] and [[reclaimStale]] are the transitions that keep jobs
  * moving even across transient errors, graceful shutdowns, and worker crashes.
  *
  * Every transition a worker makes on its own job ([[updateProgress]], [[markReady]],
  * [[markFailed]], [[release]], [[defer]]) applies only while that worker's claim still holds, and
  * otherwise changes nothing. [[reclaimStale]] can requeue a job whose worker is alive but
  * stalled, and another worker can then claim it. When the first worker gets going again,
  * it must not finish, fail, release or heartbeat a job that is no longer its own.
  */
final class IngestJobs private (session: Session[IO]) {

  /** Claims the oldest eligible `queued` job (`next_attempt_at <= now()`) and marks it
    * `running`, atomically.
    */
  def claim(workerId: String): IO[Option[ClaimedJob]] =
    session.option(IngestJobsStatements.claim)(workerId)

  /** Updates live progress (`documents_ingested`) and refreshes `claimed_at` as a
    * heartbeat so a large repository legitimately taking longer than the stale-job lease
    * window is never falsely reaped while still making progress.
    *
    * Returns `true` while this claim still holds, and `false` once the reaper or another
    * worker has taken the job.
    */
  def updateProgress(job: ClaimedJob, documentsIngested: Int): IO[Boolean] =
    session
      .execute(IngestJobsStatements.updateProgress)((documentsIngested, job))
      .map {
        case Completion.Update(count) => count > 0
        case _                        => false
      }

  /** The visibility flip's counterpart for a job: once this commits, `ingestJob(id)`
    * (spec §6) reports `ready` and the snapshot it produced.
    *
    * `note` is for a job that is ready without having ingested anything, because the
    * commit's snapshot was not its upload's to replace (ADR 0026). It goes where the
    * uploader already looks for what happened to its job, `last_error`.
    */
  def markReady(
      job: ClaimedJob,
      snapshot: SnapshotId,
      documentsIngested: Int,
      note: Option[String] = None
  ): IO[Unit] =
    session
      .execute(IngestJobsStatements.markReady)((snapshot, documentsIngested, note, job))
      .void

  /** Requeues under `maxAttempts` (with `retryDelay` backoff), or fails permanently when
    * `permanent` is set or `job.attempts >= maxAttempts`.
    */
  def markFailed(
      job: ClaimedJob,
      error: Throwable,
      maxAttempts: Int,
      retryDelay: FiniteDuration = Duration.Zero,
      permanent: Boolean = false
  ): IO[Unit] = {
    val failPermanently = !IngestJobs.requeues(job, maxAttempts, permanent)
    val status          = if failPermanently then JobStatus.Failed else JobStatus.Queued
    val delaySeconds    =
      if failPermanently then 0.0 else math.max(0.0, retryDelay.toMillis.toDouble / 1000.0)
    session
      .execute(IngestJobsStatements.markFailed)((status, describe(error), delaySeconds, job))
      .void
  }

  /** Releases a claimed job back to `queued` on graceful fiber cancellation (e.g.
    * `SIGTERM`) without consuming an attempt, so shutting down a worker never strands a
    * job in `running` or penalizes its retry budget.
    */
  def release(job: ClaimedJob): IO[Unit] =
    session.execute(IngestJobsStatements.release)(job).void

  /** Puts a claimed job back to be claimed again after `delay`, without consuming an
    * attempt: it is waiting for another job, the ingest of its commit's release (ADR
    * 0050), and has not failed at anything.
    */
  def defer(job: ClaimedJob, delay: FiniteDuration): IO[Unit] =
    session
      .execute(IngestJobsStatements.defer)((math.max(0.0, delay.toMillis.toDouble / 1000.0), job))
      .void

  /** Reclaims `running` jobs whose `claimed_at` heartbeat is older than `leaseTimeout`
    * (e.g. after a worker OOM or SIGKILL). Jobs under `maxAttempts` return to `queued`;
    * jobs already at or over `maxAttempts` transition to `failed`.
    */
  def reclaimStale(leaseTimeout: FiniteDuration, maxAttempts: Int): IO[Int] = {
    val timeoutSeconds = math.max(0.0, leaseTimeout.toMillis.toDouble / 1000.0)
    session
      .execute(IngestJobsStatements.reclaimStale)((maxAttempts, timeoutSeconds))
      .map {
        case Completion.Update(count) => count
        case _                        => 0
      }
  }

  /** The failure and every cause under it, outermost first. The upload is read through
    * fs2's `toInputStream`, which reports any failure of the underlying stream as an
    * `IOException("UpStream failed")` with the real error only as its cause.
    */
  private def describe(failure: Throwable): String =
    IngestWorker.causes(failure).map(messageOf).distinct.mkString(": ")

  private def messageOf(failure: Throwable): String =
    Option(failure.getMessage).filter(_.nonEmpty).getOrElse(failure.getClass.getName)
}

object IngestJobs {
  def sql(session: Session[IO]): IngestJobs = new IngestJobs(session)

  /** Whether [[IngestJobs.markFailed]] puts `job` back in the queue rather than failing it
    * for good: the worker's summary of the job says which it was.
    */
  def requeues(job: ClaimedJob, maxAttempts: Int, permanent: Boolean): Boolean =
    !permanent && job.attempts < maxAttempts
}

/** A job just claimed: its own id, the upload it is for, how many times (including this one)
  * a worker has now picked it up, and which worker did.
  *
  * `attempts` and `claimedBy` together identify this claim, not just this job. Every claim
  * increments `attempts`, and nothing lowers it below a later claim's count while that
  * claim runs (a release undoes only the releasing claim's own increment), so a job reaped
  * and claimed again never carries the same pair.
  */
final case class ClaimedJob(id: IngestJobId, uploadId: UploadId, attempts: Int, claimedBy: String)

private object IngestJobsStatements {

  private val claimDecoder: Decoder[ClaimedJob] =
    (Codecs.ingestJobId *: Codecs.uploadId *: int4 *: text).map {
      case (id, uploadId, attempts, claimedBy) => ClaimedJob(id, uploadId, attempts, claimedBy)
    }

  /** The job, while the claim `ClaimedJob` stands for is still the one on it. */
  private val stillClaimed: Fragment[ClaimedJob] =
    sql"""id = ${Codecs.ingestJobId} AND status = 'running'
           AND claimed_by = $text AND attempts = $int4""".contramap[ClaimedJob](job =>
      (job.id, job.claimedBy, job.attempts)
    )

  val claim: Query[String, ClaimedJob] =
    sql"""WITH next AS (
            SELECT id FROM ingest_job
             WHERE status = 'queued' AND next_attempt_at <= now()
             ORDER BY next_attempt_at, created_at
             FOR UPDATE SKIP LOCKED
             LIMIT 1
          )
          UPDATE ingest_job
             SET status = 'running', claimed_by = $text, claimed_at = now(),
                 attempts = attempts + 1, updated_at = now()
            FROM next
           WHERE ingest_job.id = next.id
          RETURNING ingest_job.id, ingest_job.upload_id, ingest_job.attempts,
                    ingest_job.claimed_by""".query(claimDecoder)

  val updateProgress: Command[(Int, ClaimedJob)] =
    sql"""UPDATE ingest_job
             SET documents_ingested = $int4, claimed_at = now(), updated_at = now()
           WHERE $stillClaimed""".command

  val markReady: Command[(SnapshotId, Int, Option[String], ClaimedJob)] =
    sql"""UPDATE ingest_job
             SET status = 'ready', snapshot_id = ${Codecs.snapshotId}, documents_ingested = $int4,
                 last_error = COALESCE(${text.opt}, last_error),
                 claimed_by = NULL, claimed_at = NULL, updated_at = now()
           WHERE $stillClaimed""".command

  val markFailed: Command[(JobStatus, String, Double, ClaimedJob)] =
    sql"""UPDATE ingest_job
             SET status = ${Codecs.jobStatus}, last_error = $text,
                 claimed_by = NULL, claimed_at = NULL,
                 next_attempt_at = now() + make_interval(secs => $float8),
                 updated_at = now()
           WHERE $stillClaimed""".command

  val release: Command[ClaimedJob] =
    sql"""UPDATE ingest_job
             SET status = 'queued', attempts = GREATEST(attempts - 1, 0),
                 claimed_by = NULL, claimed_at = NULL,
                 next_attempt_at = now(), updated_at = now()
           WHERE $stillClaimed""".command

  val defer: Command[(Double, ClaimedJob)] =
    sql"""UPDATE ingest_job
             SET status = 'queued', attempts = GREATEST(attempts - 1, 0),
                 claimed_by = NULL, claimed_at = NULL,
                 next_attempt_at = now() + make_interval(secs => $float8),
                 updated_at = now()
           WHERE $stillClaimed""".command

  val reclaimStale: Command[(Int, Double)] =
    sql"""UPDATE ingest_job
             SET status = CASE WHEN attempts >= $int4 THEN 'failed' ELSE 'queued' END,
                 claimed_by = NULL, claimed_at = NULL,
                 next_attempt_at = now(),
                 last_error = COALESCE(last_error, 'worker lease expired'),
                 updated_at = now()
           WHERE status = 'running'
             AND claimed_at < now() - make_interval(secs => $float8)""".command
}
