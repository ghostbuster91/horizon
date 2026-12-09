package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.{IO, Outcome, Poll, Ref, Resource}
import fs2.io.toInputStreamResource
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.trace.{Span, StatusCode, Tracer}
import skunk.*

import horizon.db.IngestJobId
import horizon.objects.{ObjectStore, ObjectStoreError, ObjectStoreException}
import horizon.scip.index.{ScipDocument, ScipIndexException, ScipIndexReader}
import horizon.telemetry.Correlation.Fields
import horizon.telemetry.{Log, LogContext}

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

  /** How long a job that waits for its commit's release to be ingested (ADR 0050) stays out
    * of the queue before it asks again. Short next to an ingest, long next to a claim.
    */
  val DefaultDeferDelay: FiniteDuration = 10.seconds

  /** `instance`, not `apply`: this is the implementation a binary's `worker` role
    * constructs once at startup (spec §4).
    *
    * `maxAttempts` bounds [[IngestJobs.markFailed]]'s retry for transient errors; permanent
    * failures (malformed index, missing upload object) fail immediately.
    *
    * Each job runs under `context` with its own fields (`job_id`, `upload_id`, `attempt`,
    * then `repo` and `commit` once its upload is read), so every line logged while it runs
    * names it. It is one root span of `tracer`, parent of the statements Skunk runs for
    * it, and when it lands one summary line is logged and `metrics` recorded (ADR 0032).
    */
  def instance(
      sessions: Resource[IO, Session[IO]],
      objects: ObjectStore[IO],
      workerId: String,
      maxAttempts: Int = 5,
      retryBaseDelay: FiniteDuration = DefaultRetryBaseDelay,
      retryMaxDelay: FiniteDuration = DefaultRetryMaxDelay,
      context: LogContext = LogContext.detached,
      tracer: Tracer[IO] = Tracer.noop[IO],
      metrics: JobMetrics = JobMetrics.noop,
      deferDelay: FiniteDuration = DefaultDeferDelay
  ): IngestWorker[IO] =
    new Instance(
      sessions,
      objects,
      workerId,
      maxAttempts,
      retryBaseDelay,
      retryMaxDelay,
      context,
      tracer,
      metrics,
      deferDelay
    )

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
      retryMaxDelay: FiniteDuration,
      context: LogContext,
      tracer: Tracer[IO],
      metrics: JobMetrics,
      deferDelay: FiniteDuration
  ) extends IngestWorker[IO] {

    private val ingest = SnapshotIngest.instance(sessions, objects)

    private val log: Log[IO] = Log.instance[IO]("horizon.ingest.IngestWorker", context.current)

    override def runOnce: IO[Boolean] =
      IO.uncancelable { poll =>
        poll(sessions.use(session => IngestJobs.sql(session).claim(workerId))).flatMap {
          case None          => IO.pure(false)
          case Some(claimed) =>
            tracer
              .rootSpan(
                "ingest job",
                Attribute("horizon.ingest.job_id", claimed.id: Long),
                Attribute("horizon.ingest.upload_id", claimed.uploadId.toString),
                Attribute("horizon.ingest.attempt", claimed.attempts.toLong)
              )
              .use(span => context.scoped(jobFields(claimed))(process(claimed, span, poll)))
              .as(true)
        }
      }

    private def jobFields(claimed: ClaimedJob): Map[String, String] =
      Map(
        Fields.JobId    -> claimed.id.toString,
        Fields.UploadId -> claimed.uploadId.toString,
        Fields.Attempt  -> claimed.attempts.toString,
        Fields.Worker   -> workerId
      )

    private def uploadFields(upload: UploadRow): Map[String, String] =
      Map(
        Fields.Repo   -> repoName(upload),
        Fields.Commit -> upload.commitSha
      )

    /** Runs the job and always lands it in `ready`, `queued`, or `failed` — including on
      * fiber cancellation (e.g. graceful `SIGTERM`), which releases the job back to
      * `queued` without burning an attempt, as does waiting for the commit's release to be
      * ingested by another job (ADR 0050) — then reports how it landed.
      */
    private def process(claimed: ClaimedJob, span: Span[IO], poll: Poll[IO]): IO[Unit] =
      for {
        started <- IO.monotonic
        read    <- Ref[IO].of(Option.empty[UploadRow])
        _       <- log.info(s"Claimed ingest job ${claimed.id} (attempt ${claimed.attempts})")
        work     =
          for {
            upload <-
              sessions.use(session => IndexUploads.sql(session, objects).load(claimed.uploadId))
            _ <- read.set(Some(upload))
            _ <- span.addAttributes(
                   Attribute("horizon.repo", repoName(upload)),
                   Attribute("vcs.ref.head.revision", upload.commitSha),
                   Attribute("vcs.ref.head.name", upload.ref)
                 )
            summary <- context.scoped(uploadFields(upload))(ingestUpload(claimed, upload))
            _       <- complete(claimed, summary)
          } yield summary
        _ <- poll(work)
               .guaranteeCase(outcome =>
                 landed(claimed, span, outcome)
                   .flatMap(report(claimed, span, started, read, _))
                   .handleErrorWith(log.error(s"Landing ingest job ${claimed.id} failed", _))
               )
               .handleError(_ => ())
      } yield ()

    private def landed(
        claimed: ClaimedJob,
        span: Span[IO],
        outcome: Outcome[IO, Throwable, IngestSummary]
    ): IO[JobOutcome] =
      outcome match {
        case Outcome.Succeeded(summary)             => summary.map(JobOutcome.Ready(_))
        case Outcome.Errored(_: ClaimLostException) => IO.pure(JobOutcome.ClaimLost)
        // Not a failure: the commit's release is another job's to finish first.
        case Outcome.Errored(_: ReleaseBeingWritten) => defer(claimed).as(JobOutcome.Deferred)
        case Outcome.Errored(err)                    =>
          val permanent = isPermanentFailure(err)
          span.recordException(err) *>
            span.setStatus(StatusCode.Error, describe(err)) *>
            fail(claimed, err, permanent).as(
              JobOutcome.Failed(
                describe(err),
                permanent,
                IngestJobs.requeues(claimed, maxAttempts, permanent)
              )
            )
        case Outcome.Canceled() => release(claimed).as(JobOutcome.Released)
      }

    /** The job's one summary line, and its measurements. */
    private def report(
        claimed: ClaimedJob,
        span: Span[IO],
        started: FiniteDuration,
        read: Ref[IO, Option[UploadRow]],
        outcome: JobOutcome
    ): IO[Unit] =
      for {
        upload <- read.get
        took   <- IO.monotonic.map(_ - started)
        _      <- span.addAttribute(Attribute("horizon.ingest.outcome", outcome.wireName))
        _      <- context.scoped(upload.fold(Map.empty)(uploadFields))(
               summarize(claimed, outcome, took)
             )
        _ <- metrics.record(outcome, took)
      } yield ()

    private def summarize(
        claimed: ClaimedJob,
        outcome: JobOutcome,
        took: FiniteDuration
    ): IO[Unit] = {
      val subject = s"Ingest job ${claimed.id}"
      val after   = s"after ${took.toMillis} ms"
      outcome match {
        case JobOutcome.Ready(s) if s.kept =>
          log.info(s"$subject ready $after: snapshot ${s.snapshotId} kept, nothing ingested")
        case JobOutcome.Ready(s) =>
          log.info(
            s"$subject ready $after: snapshot ${s.snapshotId}, documents=${s.documents} " +
              s"symbols=${s.symbols} definitions=${s.definitions} postings=${s.postings} " +
              s"relationships=${s.relationships} sources=${s.sources} warnings=${s.warnings}"
          )
        case JobOutcome.Failed(error, permanent, requeued) =>
          val next =
            if requeued then "requeued"
            else if permanent then "failed permanently"
            else "failed, attempts exhausted"
          log.warn(s"$subject $next $after: $error")
        case JobOutcome.Released => log.info(s"$subject released back to the queue $after")
        case JobOutcome.Deferred =>
          log.info(
            s"$subject put back $after for ${deferDelay.toSeconds} s: its commit's release is " +
              "still being ingested"
          )
        case JobOutcome.ClaimLost => log.warn(s"$subject claim lost to another worker $after")
      }
    }

    private def repoName(upload: UploadRow): String = s"${upload.repo.org}/${upload.repo.name}"

    private def describe(error: Throwable): String =
      Option(error.getMessage).filter(_.nonEmpty).getOrElse(error.getClass.getName)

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
      val dependencies =
        if upload.hasDependencyList then
          IndexUploads.instance(sessions, objects).dependencies(claimed.uploadId).map(Some(_))
        else IO.none
      val untracked = IndexUploads
        .instance(sessions, objects)
        .untrackedPaths(claimed.uploadId)
        .map(_.map(_.iterator.map(ScipDocument.normalizePath).toSet))
      toInputStreamResource(objects.read(objects.uriOf(upload.objectKey))).use { in =>
        for {
          listed    <- dependencies
          untracked <- untracked
          tools     <- IndexUploads.instance(sessions, objects).tools(claimed.uploadId)
          aliases   <- IndexUploads.instance(sessions, objects).aliases(claimed.uploadId)
          source    <- ScipIndexReader.open(in)
          request    =
            SnapshotRequest(
              upload.repo,
              upload.commitSha,
              upload.ref,
              upload.kind,
              source.metadata,
              upload.fromProtectedRef,
              listed,
              untracked,
              tools,
              aliases
            )
          summary <- ingest.run(
                       request,
                       source.documents,
                       source.externalSymbols,
                       onProgress = reportProgress
                     )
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
            summary.note
          )
      )

    private def fail(claimed: ClaimedJob, error: Throwable, permanent: Boolean): IO[Unit] = {
      val delay = retryDelayFor(claimed.attempts, retryBaseDelay, retryMaxDelay)
      sessions.use(session =>
        IngestJobs.sql(session).markFailed(claimed, error, maxAttempts, delay, permanent)
      )
    }

    private def defer(claimed: ClaimedJob): IO[Unit] =
      sessions.use(session => IngestJobs.sql(session).defer(claimed, deferDelay))

    private def release(claimed: ClaimedJob): IO[Unit] =
      sessions.use(session => IngestJobs.sql(session).release(claimed))
  }
}
