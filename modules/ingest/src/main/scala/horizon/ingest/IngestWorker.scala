package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.{IO, Outcome, Poll, Resource}
import fs2.io.toInputStreamResource
import skunk.*

import horizon.db.IngestJobId
import horizon.objects.{ObjectStore, ObjectStoreError, ObjectStoreException}
import horizon.scip.index.{ScipIndexException, ScipIndexReader}

/** The worker half of spec §4 step 2: claim a job, turn its upload into a snapshot, and
  * report back. Everything the claim needs to *do* that — object storage and the
  * database — arrives as the same interfaces ingest's own tests use, so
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

  val DefaultRetryBaseDelay: FiniteDuration = 5.seconds
  val DefaultRetryMaxDelay: FiniteDuration  = 5.minutes

  /** `instance`, not `apply`: this is the implementation a binary's `worker` role
    * constructs once at startup (spec §4).
    *
    * `maxAttempts` bounds [[IngestJobs.markFailed]]'s retry for transient errors; permanent
    * failures (malformed index, missing upload object) fail immediately.
    */
  def instance(
      sessions: Resource[IO, Session[IO]],
      objects: ObjectStore[IO],
      workerId: String,
      maxAttempts: Int = 5,
      retryBaseDelay: FiniteDuration = DefaultRetryBaseDelay,
      retryMaxDelay: FiniteDuration = DefaultRetryMaxDelay
  ): IngestWorker[IO] =
    new Instance(sessions, objects, workerId, maxAttempts, retryBaseDelay, retryMaxDelay)

  /** Distinguishes permanent failures (no retry can fix bad bytes or a missing upload)
    * from transient ones (network/S3/Postgres blips that should retry with backoff).
    */
  private[ingest] def isPermanentFailure(error: Throwable): Boolean =
    causes(error).exists {
      case _: ScipIndexException                              => true
      case ObjectStoreException(ObjectStoreError.NotFound(_)) => true
      case _                                                  => false
    }

  /** `error` and its causes, outermost first. Looked through because the index is read via
    * fs2's `toInputStream`, which wraps a failure of the object-store stream (a missing
    * upload included) in an `IOException("UpStream failed")`.
    */
  private[ingest] def causes(error: Throwable): List[Throwable] =
    List.unfold(Option(error))(_.map(e => (e, Option(e.getCause).filterNot(_ eq e))))

  private[ingest] def retryDelayFor(
      attempts: Int,
      base: FiniteDuration,
      max: FiniteDuration
  ): FiniteDuration = {
    val shift  = math.max(0, math.min(attempts - 1, 20))
    val factor = 1L << shift
    val millis =
      if base <= Duration.Zero then 0L
      else math.min(max.toMillis, base.toMillis.saturatingMultiply(factor))
    millis.millis
  }

  extension (lhs: Long) {
    private def saturatingMultiply(rhs: Long): Long =
      if lhs == 0L || rhs == 0L then 0L
      else if lhs > Long.MaxValue / rhs then Long.MaxValue
      else lhs * rhs
  }

  private final class ClaimLostException(id: IngestJobId)
      extends RuntimeException(s"ingest job $id claim lost")

  private final class Instance(
      sessions: Resource[IO, Session[IO]],
      objects: ObjectStore[IO],
      workerId: String,
      maxAttempts: Int,
      retryBaseDelay: FiniteDuration,
      retryMaxDelay: FiniteDuration
  ) extends IngestWorker[IO] {

    private val ingest = SnapshotIngest.instance(sessions, objects)

    override def runOnce: IO[Boolean] =
      IO.uncancelable { poll =>
        poll(sessions.use(session => IngestJobs.sql(session).claim(workerId))).flatMap {
          case None          => IO.pure(false)
          case Some(claimed) => process(claimed, poll).as(true)
        }
      }

    /** Runs the job and always lands it in `ready`, `queued`, or `failed` — including on
      * fiber cancellation (e.g. graceful `SIGTERM`), which releases the job back to
      * `queued` without burning an attempt.
      */
    private def process(claimed: ClaimedJob, poll: Poll[IO]): IO[Unit] = {
      val work =
        for {
          summary <- runJob(claimed)
          _       <- complete(claimed, summary)
        } yield ()

      poll(work)
        .guaranteeCase {
          case Outcome.Succeeded(_)                   => IO.unit
          case Outcome.Errored(_: ClaimLostException) => IO.unit
          case Outcome.Errored(err)                   => fail(claimed, err).handleError(_ => ())
          case Outcome.Canceled()                     => release(claimed).handleError(_ => ())
        }
        .handleError(_ => ())
    }

    private def runJob(claimed: ClaimedJob): IO[IngestSummary] =
      for {
        upload  <- sessions.use(session => IndexUploads.sql(session, objects).load(claimed.uploadId))
        summary <- ingestUpload(claimed, upload)
      } yield summary

    /** Streaming straight out of object storage — never a `ByteVector` — is the whole
      * point of [[ScipIndexReader]]'s streaming walk (spec §4): peak memory must scale
      * with the largest document, not with a hundreds-of-megabyte upload held whole first.
      */
    private def ingestUpload(claimed: ClaimedJob, upload: UploadRow): IO[IngestSummary] = {
      val reportProgress: Int => IO[Unit] = count =>
        sessions
          .use(session => IngestJobs.sql(session).updateProgress(claimed, count))
          .attempt
          .flatMap {
            // Postgres confirmed the claim no longer holds: stop ingesting instead of
            // continuing work for a job another worker owns. Transient DB errors on a
            // heartbeat are still ignored so a brief blip does not abort a healthy ingest.
            case Right(false) => IO.raiseError(ClaimLostException(claimed.id))
            case Right(true)  => IO.unit
            case Left(_)      => IO.unit
          }
      toInputStreamResource(objects.read(objects.uriOf(upload.objectKey))).use { in =>
        for {
          source <- ScipIndexReader.open(in)
          request =
            SnapshotRequest(
              upload.repo,
              upload.commitSha,
              upload.ref,
              upload.kind,
              source.metadata,
              upload.fromProtectedRef
            )
          summary <- ingest.run(request, source.documents, onProgress = reportProgress)
        } yield summary
      }
    }

    /** A kept snapshot is a `ready` job too: its commit is indexed, and a CI step that
      * waits on it should not go red because a protected ref's job got there first. The
      * note says why nothing was ingested (ADR 0026).
      */
    private def complete(claimed: ClaimedJob, summary: IngestSummary): IO[Unit] =
      sessions.use(session =>
        IngestJobs
          .sql(session)
          .markReady(
            claimed,
            summary.snapshotId,
            summary.documents,
            Option.when(summary.kept)(IngestSummary.KeptNote)
          )
      )

    private def fail(claimed: ClaimedJob, error: Throwable): IO[Unit] = {
      val permanent = isPermanentFailure(error)
      val delay     = retryDelayFor(claimed.attempts, retryBaseDelay, retryMaxDelay)
      sessions.use(session =>
        IngestJobs.sql(session).markFailed(claimed, error, maxAttempts, delay, permanent)
      )
    }

    private def release(claimed: ClaimedJob): IO[Unit] =
      sessions.use(session => IngestJobs.sql(session).release(claimed))
  }
}
