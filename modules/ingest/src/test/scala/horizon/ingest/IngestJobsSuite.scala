package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import scodec.bits.ByteVector
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite

import horizon.db.*
import horizon.objects.{ObjectKeys, RawUploadRetention}

/** `SELECT … FOR UPDATE SKIP LOCKED`, spelled out as behaviour: an empty queue is
  * `None`, a claimed job is `running` and unclaimable again, concurrent claimants never
  * double up, and a job that keeps failing requeues until `maxAttempts` and then stops.
  *
  * Every test gets its own database, for the same reason as [[IndexUploadsSuite]]: these
  * mutate `ingest_job`, and "the queue is empty" has to mean something other than "no
  * other test happened to run first".
  */
object IngestJobsSuite extends SimpleIOSuite {

  private val repo = RepoCoordinates(
    org = "acme",
    name = "queue",
    defaultBranch = "main",
    visibility = Visibility.Internal
  )

  private val bytes = ByteVector.encodeUtf8("hello").getOrElse(unexpected("could not encode"))

  test("claim on an empty queue is None") {
    for {
      harness <- IngestHarness.create("jobs_empty")
      claimed <- claim(harness, "worker")
    } yield expect(claimed.isEmpty)
  }

  test("claim takes the one queued job, and leaves nothing for a second claimant") {
    for {
      harness <- IngestHarness.create("jobs_claim")
      _       <- withSession(harness)(session => enqueue(harness, session, "1" * 40))
      first   <- claim(harness, "worker-a")
      second  <- claim(harness, "worker-b")
    } yield expect.all(first.exists(_.attempts == 1), second.isEmpty)
  }

  test("concurrent claimants never return the same job") {
    val shas = (1 to 5).map(n => n.toString * 40).toList
    for {
      harness <- IngestHarness.create("jobs_concurrent")
      _       <- withSession(harness)(session => shas.traverse(sha => enqueue(harness, session, sha)))
      claims  <-
        Sessions.pooled(harness.database.config).use { sessions =>
          List
            .fill(shas.size)(sessions.use(session => IngestJobs.sql(session).claim("worker")))
            .parSequence
        }
      ids = claims.flatten.map(_.id)
    } yield expect.all(claims.size == shas.size, ids.distinct.size == shas.size)
  }

  test("markReady records the snapshot and flips the job to ready") {
    for {
      harness    <- IngestHarness.create("jobs_ready")
      snapshotId <-
        withSession(harness) { session =>
          enqueue(harness, session, "2" * 40) *> realSnapshot(harness, session, "2" * 40)
        }
      claimed <- claim(harness, "worker").map(_.getOrElse(unexpected("expected a queued job")))
      _       <-
        withSession(harness)(session => IngestJobs.sql(session).markReady(claimed, snapshotId, 7))
      row <- jobRow(harness, claimed.id)
    } yield expect.all(row._1 == "ready", row._2.contains(snapshotId), row._3 == 7)
  }

  test("markFailed requeues under maxAttempts and fails permanently at it") {
    for {
      harness <- IngestHarness.create("jobs_failed")
      _       <- withSession(harness)(session => enqueue(harness, session, "3" * 40))
      claimed <- claim(harness, "worker").map(_.getOrElse(unexpected("expected a queued job")))
      _       <- withSession(harness)(session =>
             IngestJobs.sql(session).markFailed(claimed, RuntimeException("boom"), maxAttempts = 2)
           )
      requeued  <- jobRow(harness, claimed.id)
      reclaimed <- claim(harness, "worker").map(
                     _.getOrElse(unexpected("expected the requeue to be claimable again"))
                   )
      _ <- withSession(harness)(session =>
             IngestJobs
               .sql(session)
               .markFailed(reclaimed, RuntimeException("boom again"), maxAttempts = 2)
           )
      failed <- jobRow(harness, claimed.id)
    } yield expect.all(
      requeued._1 == "queued",
      reclaimed.attempts == 2,
      failed._1 == "failed",
      failed._4.contains("boom again")
    )
  }

  test("markFailed with retryDelay keeps the job unclaimable until next_attempt_at") {
    for {
      harness <- IngestHarness.create("jobs_backoff")
      _       <- withSession(harness)(session => enqueue(harness, session, "4" * 40))
      claimed <- claim(harness, "worker").map(_.getOrElse(unexpected("expected a queued job")))
      _       <- withSession(harness)(session =>
             IngestJobs
               .sql(session)
               .markFailed(
                 claimed,
                 RuntimeException("transient"),
                 maxAttempts = 5,
                 retryDelay = 1.hour
               )
           )
      immediate <- claim(harness, "worker")
      inFuture  <-
        withSession(harness)(
          _.unique(
            sql"SELECT next_attempt_at > now() FROM ingest_job WHERE id = ${Codecs.ingestJobId}"
              .query(bool)
          )(claimed.id)
        )
    } yield expect.all(immediate.isEmpty, inFuture)
  }

  test("markFailed with permanent = true fails immediately on the first attempt") {
    for {
      harness <- IngestHarness.create("jobs_permanent")
      _       <- withSession(harness)(session => enqueue(harness, session, "5" * 40))
      claimed <- claim(harness, "worker").map(_.getOrElse(unexpected("expected a queued job")))
      _       <- withSession(harness)(session =>
             IngestJobs
               .sql(session)
               .markFailed(
                 claimed,
                 RuntimeException("bad protobuf"),
                 maxAttempts = 5,
                 permanent = true
               )
           )
      row   <- jobRow(harness, claimed.id)
      again <- claim(harness, "worker")
    } yield expect.all(
      claimed.attempts == 1,
      row._1 == "failed",
      row._4.contains("bad protobuf"),
      again.isEmpty
    )
  }

  test("updateProgress records documents_ingested and refreshes the claimed_at heartbeat") {
    for {
      harness <- IngestHarness.create("jobs_progress")
      _       <- withSession(harness)(session => enqueue(harness, session, "6" * 40))
      claimed <- claim(harness, "worker").map(_.getOrElse(unexpected("expected a queued job")))
      _       <- withSession(harness)(
             _.execute(
               sql"""UPDATE ingest_job
                        SET claimed_at = now() - interval '30 minutes'
                      WHERE id = ${Codecs.ingestJobId}""".command
             )(claimed.id)
           )
      updated <-
        withSession(harness)(session => IngestJobs.sql(session).updateProgress(claimed, 12))
      row   <- jobRow(harness, claimed.id)
      fresh <- withSession(harness)(
                 _.unique(
                   sql"""SELECT claimed_at > now() - interval '1 minute'
                           FROM ingest_job WHERE id = ${Codecs.ingestJobId}""".query(bool)
                 )(claimed.id)
               )
    } yield expect.all(updated, row._1 == "running", row._3 == 12, fresh)
  }

  test("release returns a running job to queued without consuming an attempt") {
    for {
      harness   <- IngestHarness.create("jobs_release")
      _         <- withSession(harness)(session => enqueue(harness, session, "7" * 40))
      claimed   <- claim(harness, "worker-1").map(_.getOrElse(unexpected("expected a queued job")))
      _         <- withSession(harness)(session => IngestJobs.sql(session).release(claimed))
      reclaimed <- claim(harness, "worker-2").map(
                     _.getOrElse(unexpected("expected released job to be claimable"))
                   )
    } yield expect.all(claimed.attempts == 1, reclaimed.id == claimed.id, reclaimed.attempts == 1)
  }

  test("reclaimStale requeues stale running jobs, fails exhausted ones, and spares fresh leases") {
    for {
      harness <- IngestHarness.create("jobs_reclaim")
      _       <- withSession(harness) { session =>
             enqueue(harness, session, "8" * 40) *>
               enqueue(harness, session, "9" * 40) *>
               enqueue(harness, session, "a" * 40)
           }
      staleRetry <- claim(harness, "dead-1").map(_.getOrElse(unexpected("job 1")))
      staleMax   <- claim(harness, "dead-2").map(_.getOrElse(unexpected("job 2")))
      fresh      <- claim(harness, "alive").map(_.getOrElse(unexpected("job 3")))
      _          <- withSession(harness) { session =>
             session.execute(
               sql"""UPDATE ingest_job
                        SET claimed_at = now() - interval '30 minutes'
                      WHERE id = ${Codecs.ingestJobId}""".command
             )(staleRetry.id) *>
               session.execute(
                 sql"""UPDATE ingest_job
                          SET claimed_at = now() - interval '30 minutes', attempts = 3
                        WHERE id = ${Codecs.ingestJobId}""".command
               )(staleMax.id)
           }
      reclaimed <-
        withSession(harness)(session =>
          IngestJobs.sql(session).reclaimStale(leaseTimeout = 15.minutes, maxAttempts = 3)
        )
      retryRow <- jobRow(harness, staleRetry.id)
      maxRow   <- jobRow(harness, staleMax.id)
      freshRow <- jobRow(harness, fresh.id)
    } yield expect.all(
      reclaimed == 2,
      retryRow._1 == "queued",
      maxRow._1 == "failed",
      maxRow._4.contains("worker lease expired"),
      freshRow._1 == "running"
    )
  }

  test("a claim that was reaped and claimed again no longer changes the job") {
    for {
      harness    <- IngestHarness.create("jobs_lost_claim")
      snapshotId <-
        withSession(harness) { session =>
          enqueue(harness, session, "b" * 40) *> realSnapshot(harness, session, "b" * 40)
        }
      stalled <- claim(harness, "worker").map(_.getOrElse(unexpected("expected a queued job")))
      _       <- withSession(harness)(
             _.execute(
               sql"""UPDATE ingest_job
                        SET claimed_at = now() - interval '30 minutes'
                      WHERE id = ${Codecs.ingestJobId}""".command
             )(stalled.id)
           )
      _ <- withSession(harness)(session =>
             IngestJobs.sql(session).reclaimStale(leaseTimeout = 15.minutes, maxAttempts = 5)
           )
      // The same worker id on purpose: two fibers of one worker can hold the old and the
      // new claim, so the attempt count has to tell them apart.
      current <- claim(harness, "worker").map(_.getOrElse(unexpected("expected a requeued job")))
      updated <- withSession(harness) { session =>
                   val jobs = IngestJobs.sql(session)
                   for {
                     stillHeld <- jobs.updateProgress(stalled, 99)
                     _         <-
                       jobs.markFailed(stalled, RuntimeException("late failure"), maxAttempts = 5)
                     _ <- jobs.release(stalled)
                     _ <- jobs.markReady(stalled, snapshotId, 99)
                   } yield stillHeld
                 }
      row    <- jobRow(harness, current.id)
      holder <- withSession(harness)(
                  _.unique(
                    sql"""SELECT claimed_by, attempts
                           FROM ingest_job WHERE id = ${Codecs.ingestJobId}"""
                      .query(text.opt *: int4)
                  )(current.id)
                )
    } yield expect.all(
      !updated,
      current.id == stalled.id,
      current.attempts == 2,
      row._1 == "running",
      row._2.isEmpty,
      row._3 != 99,
      row._4.contains("worker lease expired"),
      holder == (Some("worker"), 2)
    )
  }

  private def claim(harness: IngestHarness, workerId: String): IO[Option[ClaimedJob]] =
    withSession(harness)(session => IngestJobs.sql(session).claim(workerId))

  private def withSession[A](harness: IngestHarness)(use: Session[IO] => IO[A]): IO[A] =
    Sessions.single(harness.database.config).use(use)

  private def jobRow(
      harness: IngestHarness,
      id: IngestJobId
  ): IO[(String, Option[SnapshotId], Int, Option[String])] =
    withSession(harness)(
      _.unique(
        sql"""SELECT status, snapshot_id, documents_ingested, last_error
                FROM ingest_job WHERE id = ${Codecs.ingestJobId}"""
          .query(text *: Codecs.snapshotId.opt *: int4 *: text.opt)
      )(id)
    )

  /** Enqueues through the real path — `create` then `finalize` — rather than inserting
    * `ingest_job` by hand, so these tests exercise [[IngestJobs]] against jobs the way
    * [[IndexUploads]] actually produces them.
    */
  private def enqueue(
      harness: IngestHarness,
      session: Session[IO],
      commitSha: String
  ): IO[IngestJobId] = {
    val uploads = IndexUploads.sql(session, harness.objects)
    for {
      created <- uploads.create(
                   repo,
                   commitSha,
                   "refs/heads/main",
                   SnapshotKind.BranchHead,
                   "scip-java",
                   bytes.size,
                   15.minutes
                 )
      key     = ObjectKeys.rawUpload(RawUploadRetention.Expiring, created.id.value)
      _      <- harness.objects.put(key, bytes)
      result <- uploads.finalize(created.id)
    } yield result.getOrElse(unexpected(s"finalize did not enqueue a job: $result"))
  }

  /** A real `snapshot` row for `markReady` to point at — the column is a foreign key, so
    * a fabricated id would fail the update rather than exercise it.
    */
  private def realSnapshot(
      harness: IngestHarness,
      session: Session[IO],
      commitSha: String
  ): IO[SnapshotId] = {
    val writer  = SnapshotWriter.sql(session, harness.objects)
    val request = SnapshotRequest(
      repo,
      commitSha,
      "refs/heads/main",
      SnapshotKind.BranchHead,
      IngestHarness.metadata()
    )
    writer.upsertRepo(repo).flatMap(repoId => writer.replaceSnapshot(repoId, request)).map(_.id)
  }
}
