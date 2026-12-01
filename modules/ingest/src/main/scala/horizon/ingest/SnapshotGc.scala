package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.*
import skunk.codec.all.*
import skunk.data.Completion
import skunk.implicits.*

import horizon.db.{Codecs, SnapshotId}
import horizon.objects.{ObjectKeys, ObjectStore}

/** Retention policy for [[SnapshotGc]] (spec §3).
  *
  *   - `defaultBranchRetainCount`: how many `branch_head` snapshots (including the current
  *     `ready` one) to retain on each repository's `default_branch` per tool. Non-default
  *     branches keep only their current `ready` snapshot; superseded ones are dropped.
  *   - `releaseGracePeriod`: minimum age past `indexed_at` before a release snapshot
  *     reported by `droppable_release_snapshot` is eligible for deletion, giving newly
  *     published releases a buffer before their first consumer lands.
  *   - `failedRetention`: how long to keep `failed` snapshots before removing their
  *     partial rows and any occurrence blobs written before the failure.
  *   - `sessionExpiredRetention`: how long to keep expired rows in `session` before
  *     purging them, preserving a short diagnostic window.
  */
final case class GcPolicy(
    defaultBranchRetainCount: Int = 3,
    releaseGracePeriod: FiniteDuration = 1.hour,
    failedRetention: FiniteDuration = 24.hours,
    sessionExpiredRetention: FiniteDuration = 7.days
)

/** Counters returned by one pass of [[SnapshotGc.runOnce]]. */
final case class GcReport(
    branchHeadDropped: Int,
    releaseDropped: Int,
    failedDropped: Int,
    /** Objects deleted under the dropped snapshots' prefixes: occurrence blobs and, since
      * ADR 0014, source texts.
      */
    blobsDeleted: Int,
    uploadsAbandoned: Int,
    oauthAttemptsDeleted: Int,
    sessionsDeleted: Int
) {
  def totalDroppedSnapshots: Int = branchHeadDropped + releaseDropped + failedDropped
}

/** Retention and housekeeping sweeps (spec §3, §4, §5).
  *
  * Runs periodically from the worker role:
  *   1. Drops superseded `branch_head` snapshots beyond the retention window, deleting
  *      their `snapshots/<id>/` occurrence-blob prefix from object storage first.
  *   2. Drops old `failed` snapshots and any partial blobs they wrote.
  *   3. Drops unconsumed `release` snapshots reported by `droppable_release_snapshot` once
  *      past `releaseGracePeriod` (leaving permanent raw uploads intact).
  *   4. Marks expired `awaiting_upload` rows in `index_upload` as `abandoned`.
  *   5. Prunes expired `oauth_attempt` and old expired `session` rows.
  */
trait SnapshotGc[F[_]] {
  def runOnce: F[GcReport]
}

object SnapshotGc {

  def instance(
      sessions: Resource[IO, Session[IO]],
      objects: ObjectStore[IO],
      policy: GcPolicy = GcPolicy()
  ): SnapshotGc[IO] =
    new Instance(sessions, objects, policy)

  private final class Instance(
      sessions: Resource[IO, Session[IO]],
      objects: ObjectStore[IO],
      policy: GcPolicy
  ) extends SnapshotGc[IO] {

    override def runOnce: IO[GcReport] =
      for {
        branchHeadResult <- sweepBranchHeads
        failedResult     <- sweepFailedSnapshots
        releaseResult    <- sweepDroppableReleases
        uploadsAbandoned <- abandonExpiredUploads
        oauthDeleted     <- pruneExpiredOAuthAttempts
        sessionsDeleted  <- pruneExpiredSessions
      } yield GcReport(
        branchHeadDropped = branchHeadResult._1,
        releaseDropped = releaseResult._1,
        failedDropped = failedResult._1,
        blobsDeleted = branchHeadResult._2 + failedResult._2 + releaseResult._2,
        uploadsAbandoned = uploadsAbandoned,
        oauthAttemptsDeleted = oauthDeleted,
        sessionsDeleted = sessionsDeleted
      )

    private def sweepBranchHeads: IO[(Int, Int)] =
      sessions
        .use(
          _.execute(SnapshotGcStatements.droppableBranchHeads)(
            math.max(1, policy.defaultBranchRetainCount)
          )
        )
        .flatMap(deleteWithBlobs)

    private def sweepFailedSnapshots: IO[(Int, Int)] = {
      val retentionSeconds = secondsOf(policy.failedRetention)
      for {
        // Retire snapshots left stuck in `pending`/`ingesting` by a crashed worker once
        // no running job owns them, so the failed sweep below cleans both DB and S3.
        _   <- sessions.use(_.execute(SnapshotGcStatements.failAbandonedIngesting)(retentionSeconds))
        ids <-
          sessions.use(_.execute(SnapshotGcStatements.expiredFailedSnapshots)(retentionSeconds))
        res <- deleteWithBlobs(ids)
      } yield res
    }

    /** Retires eligible unconsumed releases to `superseded` before deleting their S3 source
      * objects (ADR 0014): once `superseded`, no read sees the snapshot, and if S3 deletion
      * fails mid-pass, the next GC run picks up the `superseded` row and finishes cleaning
      * it up. Conversely, if a consumer flips to `ready` before `retireDroppableRelease`,
      * the `UPDATE` affects 0 rows and S3 is never touched for the live release.
      */
    private def sweepDroppableReleases: IO[(Int, Int)] =
      for {
        candidates <- sessions.use(
                        _.execute(SnapshotGcStatements.droppableReleases)(
                          secondsOf(policy.releaseGracePeriod)
                        )
                      )
        _ <- candidates.traverse_(id =>
               sessions.use(_.execute(SnapshotGcStatements.retireDroppableRelease)(id)).void
             )
        superseded <- sessions.use(_.execute(SnapshotGcStatements.supersededReleases))
        result     <- deleteWithBlobs(superseded)
      } yield result

    /** Deletes occurrence blobs before removing the `snapshot` row so a transient object
      * store error leaves the row intact for the next GC pass instead of orphaning blobs.
      */
    private def deleteWithBlobs(ids: List[SnapshotId]): IO[(Int, Int)] =
      ids
        .traverse { id =>
          for {
            blobs   <- objects.deletePrefix(ObjectKeys.snapshotPrefix(id.value))
            removed <-
              sessions.use { session =>
                session.execute(SnapshotGcStatements.deleteInactiveSnapshot)(id).map(deletedCount)
              }
          } yield (removed, blobs)
        }
        .map(results => (results.map(_._1).sum, results.map(_._2).sum))

    private def abandonExpiredUploads: IO[Int] =
      sessions.use { session =>
        session.execute(SnapshotGcStatements.abandonExpiredUploads).map {
          case Completion.Update(count) => count
          case _                        => 0
        }
      }

    private def pruneExpiredOAuthAttempts: IO[Int] =
      sessions.use { session =>
        session.execute(SnapshotGcStatements.pruneExpiredOAuthAttempts).map(deletedCount)
      }

    private def pruneExpiredSessions: IO[Int] =
      sessions.use { session =>
        session
          .execute(SnapshotGcStatements.pruneExpiredSessions)(
            secondsOf(policy.sessionExpiredRetention)
          )
          .map(deletedCount)
      }

    private def secondsOf(duration: FiniteDuration): Double =
      math.max(0.0, duration.toMillis.toDouble / 1000.0)

    private def deletedCount(completion: Completion): Int = completion match {
      case Completion.Delete(count) => count
      case _                        => 0
    }
  }
}

private object SnapshotGcStatements {

  /** Keeps every `ready` branch-head snapshot and the newest `K` snapshots (by
    * `indexed_at DESC NULLS LAST, id DESC`) per `(repo_id, ref, tool_name)` on each
    * repo's `default_branch`; everything else in `superseded` is droppable.
    */
  val droppableBranchHeads: Query[Int, SnapshotId] =
    sql"""WITH ranked AS (
            SELECT s.id,
                   s.status,
                   (s.ref = 'refs/heads/' || r.default_branch OR s.ref = r.default_branch) AS is_default_branch,
                   row_number() OVER (
                     PARTITION BY s.repo_id, s.ref, s.tool_name
                     ORDER BY s.indexed_at DESC NULLS LAST, s.id DESC
                   ) AS rn
              FROM snapshot s
              JOIN repo r ON r.id = s.repo_id
             WHERE s.kind = 'branch_head'
               AND s.status IN ('ready', 'superseded')
          )
          SELECT id
            FROM ranked
           WHERE status = 'superseded'
             AND (NOT is_default_branch OR rn > $int4)
           ORDER BY id""".query(Codecs.snapshotId)

  val failAbandonedIngesting: Command[Double] =
    sql"""UPDATE snapshot s
             SET status = 'failed'
           WHERE s.status IN ('pending', 'ingesting')
             AND s.created_at < now() - make_interval(secs => $float8)
             AND NOT EXISTS (
               SELECT 1
                 FROM ingest_job j
                 JOIN index_upload u ON u.id = j.upload_id
                WHERE j.status = 'running'
                  AND u.repo_id = s.repo_id
                  AND u.commit_sha = s.commit_sha
                  AND u.tool_name = s.tool_name
             )""".command

  val expiredFailedSnapshots: Query[Double, SnapshotId] =
    sql"""SELECT id
            FROM snapshot
           WHERE status = 'failed'
             AND created_at < now() - make_interval(secs => $float8)
           ORDER BY id""".query(Codecs.snapshotId)

  val droppableReleases: Query[Double, SnapshotId] =
    sql"""SELECT d.snapshot_id
            FROM droppable_release_snapshot d
            JOIN snapshot s ON s.id = d.snapshot_id
           WHERE s.indexed_at IS NOT NULL
             AND s.indexed_at < now() - make_interval(secs => $float8)
           ORDER BY d.snapshot_id""".query(Codecs.snapshotId)

  val supersededReleases: Query[Void, SnapshotId] =
    sql"""SELECT id
            FROM snapshot
           WHERE kind = 'release'
             AND status = 'superseded'
           ORDER BY id""".query(Codecs.snapshotId)

  val deleteInactiveSnapshot: Command[SnapshotId] =
    sql"""DELETE FROM snapshot
           WHERE id = ${Codecs.snapshotId}
             AND status IN ('superseded', 'failed')""".command

  /** Re-checks `droppable_release_snapshot` inside the `UPDATE` so a consumer flipping to
    * `ready` between candidate selection and retirement cannot have its release retired out
    * from under it.
    */
  val retireDroppableRelease: Command[SnapshotId] =
    sql"""UPDATE snapshot
             SET status = 'superseded'
           WHERE id = ${Codecs.snapshotId}
             AND id IN (SELECT snapshot_id FROM droppable_release_snapshot)""".command

  val abandonExpiredUploads: Command[Void] =
    sql"""UPDATE index_upload
             SET state = 'abandoned'
           WHERE state = 'awaiting_upload'
             AND expires_at < now()""".command

  val pruneExpiredOAuthAttempts: Command[Void] =
    sql"""DELETE FROM oauth_attempt
           WHERE expires_at < now()""".command

  val pruneExpiredSessions: Command[Double] =
    sql"""DELETE FROM session
           WHERE expires_at < now() - make_interval(secs => $float8)""".command
}
