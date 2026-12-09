package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.*
import skunk.codec.all.*
import skunk.data.Completion
import skunk.implicits.*

import horizon.db.{Codecs, SnapshotId, UploadId}
import horizon.objects.{ObjectKeys, ObjectStore, ObjectStoreException, ObjectUri}

/** Retention policy for [[SnapshotGc]] (spec §3).
  *
  *   - `defaultBranchRetainCount`: how many `branch_head` snapshots (including the current
  *     `ready` one) to retain on each repository's `default_branch`. Non-default
  *     branches keep only their current `ready` snapshot; superseded ones are dropped.
  *   - `releaseGracePeriod`: how long a release is kept at a time (ADR 0050 decision 7).
  *     A version is published before it is used, so a release has to outlive the wait for
  *     its first consumer. `snapshot.kept_until` is set one period ahead when a snapshot
  *     becomes a release; when that time has passed, `droppable_release_snapshot` is asked
  *     once, and the release is either retired or kept another period. One setting for the
  *     deployment.
  *   - `failedRetention`: how long to keep `failed` snapshots before removing their
  *     partial rows and any occurrence blobs written before the failure.
  *   - `sessionExpiredRetention`: how long to keep expired rows in `session` before
  *     purging them, preserving a short diagnostic window.
  *   - `branchIdleRetention`: how long the `ready` snapshot of a ref off the default
  *     branch is kept after it was indexed, when nothing newer arrives for that ref (ADR
  *     0028). A branch or pull request still being worked on uploads again well within
  *     it; one that was merged, closed or abandoned does not.
  *   - `sourceTextGracePeriod`: how long after ingest last claimed a stored source text
  *     (ADR 0033) it is kept with no document naming it. Ingest claims a text before it
  *     writes the document that names it, so this must outlast writing one document by
  *     far; it also keeps a text a branch dropped around for the next snapshot to bring
  *     back without writing it again.
  */
final case class GcPolicy(
    defaultBranchRetainCount: Int = 3,
    releaseGracePeriod: FiniteDuration = 14.days,
    failedRetention: FiniteDuration = 24.hours,
    sessionExpiredRetention: FiniteDuration = 7.days,
    branchIdleRetention: FiniteDuration = 30.days,
    sourceTextGracePeriod: FiniteDuration = 24.hours
)

/** Counters returned by one pass of [[SnapshotGc.runOnce]]. */
final case class GcReport(
    /** `ready` snapshots of idle refs retired this pass. They are then dropped, and so are
      * counted in [[branchHeadDropped]] as well.
      */
    idleRetired: Int,
    branchHeadDropped: Int,
    releaseDropped: Int,
    failedDropped: Int,
    /** Objects deleted under the dropped snapshots' prefixes: occurrence blobs and, since
      * ADR 0014, source texts.
      */
    blobsDeleted: Int,
    /** Stored source texts no document named any more (ADR 0033), rows and objects. */
    sourceTextsDeleted: Int,
    /** `source_text_search` rows pruned because no `branch_head` document names their
      * `source_text` any more (ADR 0039; e.g. retained only by a `release`).
      */
    searchTextsPruned: Int = 0,
    uploadsAbandoned: Int,
    /** Staged dependency lists dropped (ADR 0036): one per upload, not per row. */
    dependencyListsDropped: Int,
    /** Staged lists of untracked paths cleared (ADR 0046), one per upload. */
    untrackedListsDropped: Int = 0,
    /** Staged package aliases dropped (ADR 0051), one per alias. */
    stagedAliasesDropped: Int = 0,
    oauthAttemptsDeleted: Int,
    sessionsDeleted: Int
) {
  def totalDroppedSnapshots: Int = branchHeadDropped + releaseDropped + failedDropped
}

/** Retention and housekeeping sweeps (spec §3, §4, §5).
  *
  * Runs periodically from the worker role:
  *   0. Retires the `ready` snapshot of a ref off the default branch that has been idle
  *      for `branchIdleRetention` (ADR 0028), so that step 1 drops it.
  *   1. Drops superseded `branch_head` snapshots beyond the retention window, deleting
  *      their `snapshots/<id>/` occurrence-blob prefix from object storage first.
  *   2. Drops old `failed` snapshots and any partial blobs they wrote.
  *   3. Gives a release its first `kept_until`, and asks of each release whose date has
  *      passed whether `droppable_release_snapshot` would drop it: if so it is dropped
  *      (leaving permanent raw uploads intact), if not it is kept one more
  *      `releaseGracePeriod` (ADR 0050).
  *   4. Deletes the stored source texts that no document names any more, now that steps
  *      1–3 have dropped theirs (ADR 0033).
  *   5. Marks expired `awaiting_upload` rows in `index_upload` as `abandoned`, then drops
  *      the dependency lists, untracked paths and package aliases staged for uploads that
  *      are abandoned or whose job is finished (ADR 0036, 0046, 0051).
  *   6. Prunes expired `oauth_attempt` and old expired `session` rows.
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
        idleRetired       <- retireIdleBranchHeads
        branchHeadResult  <- sweepBranchHeads
        failedResult      <- sweepFailedSnapshots
        releaseResult     <- sweepDroppableReleases
        sourceTexts       <- sweepSourceTexts(0)
        searchTextsPruned <- pruneReleaseOnlySearchTexts(0)
        uploadsAbandoned  <- abandonExpiredUploads
        listsDropped      <- dropFinishedDependencyLists
        untrackedDropped  <- dropFinishedUntrackedLists
        aliasesDropped    <- dropFinishedAliases
        oauthDeleted      <- pruneExpiredOAuthAttempts
        sessionsDeleted   <- pruneExpiredSessions
      } yield GcReport(
        idleRetired = idleRetired,
        branchHeadDropped = branchHeadResult._1,
        releaseDropped = releaseResult._1,
        failedDropped = failedResult._1,
        blobsDeleted = branchHeadResult._2 + failedResult._2 + releaseResult._2,
        sourceTextsDeleted = sourceTexts,
        searchTextsPruned = searchTextsPruned,
        uploadsAbandoned = uploadsAbandoned,
        dependencyListsDropped = listsDropped,
        untrackedListsDropped = untrackedDropped,
        stagedAliasesDropped = aliasesDropped,
        oauthAttemptsDeleted = oauthDeleted,
        sessionsDeleted = sessionsDeleted
      )

    /** Before [[sweepBranchHeads]], which is what then deletes them and their objects. */
    private def retireIdleBranchHeads: IO[Int] =
      sessions.use { session =>
        session
          .execute(SnapshotGcStatements.retireIdleBranchHeads)(
            secondsOf(policy.branchIdleRetention)
          )
          .map {
            case Completion.Update(count) => count
            case _                        => 0
          }
      }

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

    /** A release is kept a period at a time (ADR 0050 decision 7). In one transaction:
      *
      *   1. a release without a date gets its first: one it was ingested as, one a head
      *      became, one that was there before there were dates;
      *   2. a release whose date has passed, and which `droppable_release_snapshot` would
      *      drop, is retired;
      *   3. a release whose date has passed and which was not retired is kept one period
      *      more.
      *
      * Nothing is asked in between: a release whose last consumer left stays until its
      * date, and one that was consumed only between two checks is not kept by that.
      *
      * Retiring marks it `superseded` before its objects are deleted (ADR 0014): once
      * `superseded`, no read sees the snapshot, and if S3 deletion fails mid-pass, the next
      * GC run picks up the `superseded` row and finishes cleaning it up.
      */
    private def sweepDroppableReleases: IO[(Int, Int)] = {
      val period = secondsOf(policy.releaseGracePeriod)
      for {
        _ <- sessions.use { session =>
               session.transaction.use { _ =>
                 session.execute(SnapshotGcStatements.startReleaseLeases)(period) *>
                   session.execute(SnapshotGcStatements.retireDroppableReleases) *>
                   session.execute(SnapshotGcStatements.renewReleaseLeases)(period)
               }
             }
        superseded <- sessions.use(_.execute(SnapshotGcStatements.supersededReleases))
        result     <- deleteWithBlobs(superseded)
      } yield result
    }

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

    /** Rows first, then their objects, a batch at a time until a batch comes back short.
      *
      * Not the other way around: between an object's delete and its row's, ingest could
      * claim the row, find it `stored` and name an object that is gone. Deleting the row
      * first makes the next claim of that text a new row with a fresh generation UUID in
      * its object key ([[ObjectKeys.sourceText]]), so this pass's delayed `objects.delete`
      * removes only the deleted row's object and can never clobber the new row's. What this
      * order can leave behind instead is an unreferenced object if deleting it fails.
      */
    private def sweepSourceTexts(deletedSoFar: Int): IO[Int] = {
      val grace = secondsOf(policy.sourceTextGracePeriod)
      for {
        uris <- sessions.use(
                  _.execute(SnapshotGcStatements.deleteUnusedSourceTexts)(
                    (grace, SnapshotGcStatements.SourceTextBatch, grace)
                  )
                )
        keys <- uris.traverse(uri =>
                  IO.fromEither(ObjectUri.parse(uri).bimap(ObjectStoreException(_), _.key))
                )
        _      <- IO.whenA(keys.nonEmpty)(objects.delete(keys).void)
        total   = deletedSoFar + keys.size
        result <-
          if keys.size < SnapshotGcStatements.SourceTextBatch then IO.pure(total)
          else sweepSourceTexts(total)
      } yield result
    }

    /** Drops `source_text_search` rows whose `source_text` is no longer referenced by any
      * `branch_head` document (e.g., kept alive only by a `release` snapshot), once past
      * `sourceTextGracePeriod` (ADR 0039). Unreferenced `source_text` rows already cascaded
      * in [[sweepSourceTexts]].
      */
    private def pruneReleaseOnlySearchTexts(deletedSoFar: Int): IO[Int] = {
      val grace = secondsOf(policy.sourceTextGracePeriod)
      for {
        deleted <- sessions.use(
                     _.execute(SnapshotGcStatements.pruneReleaseOnlySearchTexts)(
                       (grace, SnapshotGcStatements.SourceTextBatch, grace)
                     ).map(deletedCount)
                   )
        total   = deletedSoFar + deleted
        result <-
          if deleted < SnapshotGcStatements.SourceTextBatch then IO.pure(total)
          else pruneReleaseOnlySearchTexts(total)
      } yield result
    }

    private def abandonExpiredUploads: IO[Int] =
      sessions.use { session =>
        session.execute(SnapshotGcStatements.abandonExpiredUploads).map {
          case Completion.Update(count) => count
          case _                        => 0
        }
      }

    /** A list is needed until its job has made it the snapshot's. A job that is requeued
      * is neither `ready` nor `failed`, so its retry still finds the list.
      */
    private def dropFinishedDependencyLists: IO[Int] =
      sessions.use(_.execute(SnapshotGcStatements.dropFinishedDependencyLists).map(_.size))

    /** The same rule for the untracked paths an upload staged (ADR 0046). */
    private def dropFinishedUntrackedLists: IO[Int] =
      sessions.use { session =>
        session.execute(SnapshotGcStatements.dropFinishedUntrackedLists).map {
          case Completion.Update(count) => count
          case _                        => 0
        }
      }

    /** And for the aliases an upload staged (ADR 0051). */
    private def dropFinishedAliases: IO[Int] =
      sessions.use(_.execute(SnapshotGcStatements.dropFinishedAliases).map(deletedCount))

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

  /** The last snapshot of a ref that stopped uploading (ADR 0028): nothing supersedes it,
    * since only a newer snapshot on the same ref does. Three kinds of snapshot are never
    * idle, however old:
    *
    *   - the default branch's head, which is what the repository is to every other one
    *     (ADR 0027), and of a quiet library is rightly months old;
    *   - a `release`, which goes when nothing depends on it any more (ADR 0005). A head
    *     that carries one is idle like any other head, and stays as that release
    *     ([[HeadEnding]], ADR 0050);
    *   - one uploaded from a ref GHE protects (ADR 0026): a maintenance branch such as
    *     `release/1.x` is quiet for long stretches and still somebody's checkout.
    *
    * The default branch is matched in both spellings, as [[droppableBranchHeads]] does.
    */
  val retireIdleBranchHeads: Command[Double] =
    sql"""UPDATE snapshot s
             SET #${HeadEnding.set("s")}
            FROM repo r
           WHERE r.id = s.repo_id
             AND s.kind = 'branch_head'
             AND s.status = 'ready'
             AND NOT s.from_protected_ref
             AND s.ref <> 'refs/heads/' || r.default_branch
             AND s.ref <> r.default_branch
             AND COALESCE(s.indexed_at, s.created_at) < now() - make_interval(secs => $float8)""".command

  /** Keeps every `ready` branch-head snapshot and the newest `K` snapshots (by
    * `indexed_at DESC NULLS LAST, id DESC`) per `(repo_id, ref)` on each
    * repo's `default_branch`; everything else in `superseded` is droppable.
    */
  val droppableBranchHeads: Query[Int, SnapshotId] =
    sql"""WITH ranked AS (
            SELECT s.id,
                   s.status,
                   (s.ref = 'refs/heads/' || r.default_branch OR s.ref = r.default_branch) AS is_default_branch,
                   row_number() OVER (
                     PARTITION BY s.repo_id, s.ref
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
             )""".command

  val expiredFailedSnapshots: Query[Double, SnapshotId] =
    sql"""SELECT id
            FROM snapshot
           WHERE status = 'failed'
             AND created_at < now() - make_interval(secs => $float8)
           ORDER BY id""".query(Codecs.snapshotId)

  /** A release `SnapshotGc` has not seen yet is kept one period from now. */
  val startReleaseLeases: Command[Double] =
    sql"""UPDATE snapshot
             SET kept_until = now() + make_interval(secs => $float8)
           WHERE kind = 'release'
             AND status = 'ready'
             AND kept_until IS NULL""".command

  /** The releases whose date has passed and which the view would drop. Checked inside the
    * `UPDATE`, so a consumer flipping to `ready` just before it cannot have its release
    * retired out from under it.
    */
  val retireDroppableReleases: Command[Void] =
    sql"""UPDATE snapshot
             SET status = 'superseded'
           WHERE kind = 'release'
             AND status = 'ready'
             AND kept_until < now()
             AND id IN (SELECT snapshot_id FROM droppable_release_snapshot)""".command

  /** What [[retireDroppableReleases]] left `ready` is read for something: one period more. */
  val renewReleaseLeases: Command[Double] =
    sql"""UPDATE snapshot
             SET kept_until = now() + make_interval(secs => $float8)
           WHERE kind = 'release'
             AND status = 'ready'
             AND kept_until < now()""".command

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

  /** Rows per [[deleteUnusedSourceTexts]], so that one pass after a large drop does not
    * hold every URI it deleted at once.
    */
  val SourceTextBatch: Int = 1000

  /** Stored source texts (ADR 0033) no document names, unclaimed for the grace period.
    *
    * `FOR UPDATE OF c SKIP LOCKED` skips rows a concurrent claim or another worker's GC
    * pass already holds rather than blocking the batch, and ordering by `(last_used_at, id)`
    * matches `source_text_by_last_used`. The outer `last_used_at` check still guards against
    * a claim that committed right before `FOR UPDATE` acquired the row lock.
    */
  val deleteUnusedSourceTexts: Query[(Double, Int, Double), String] =
    sql"""DELETE FROM source_text st
           WHERE st.id IN (
                   SELECT c.id
                     FROM source_text c
                    WHERE c.last_used_at < now() - make_interval(secs => $float8)
                      AND NOT EXISTS (SELECT 1 FROM document d WHERE d.source_text_id = c.id)
                    ORDER BY c.last_used_at, c.id
                    LIMIT $int4
                      FOR UPDATE OF c SKIP LOCKED
                 )
             AND st.last_used_at < now() - make_interval(secs => $float8)
       RETURNING st.uri""".query(text)

  /** `source_text_search` entries whose `source_text` is no longer referenced by any
    * `branch_head` document and has not been claimed within `sourceTextGracePeriod`.
    *
    * Uses `FOR UPDATE OF s SKIP LOCKED` and re-checks `last_used_at` in the outer `DELETE`
    * for the same concurrency reason as [[deleteUnusedSourceTexts]]: a concurrent
    * `branch_head` claim updates `last_used_at` and keeps its search row intact.
    */
  val pruneReleaseOnlySearchTexts: Command[(Double, Int, Double)] =
    sql"""DELETE FROM source_text_search sts
           WHERE sts.source_text_id IN (
                   SELECT c.id
                     FROM source_text c
                     JOIN source_text_search s ON s.source_text_id = c.id
                    WHERE c.last_used_at < now() - make_interval(secs => $float8)
                      AND NOT EXISTS (
                            SELECT 1
                              FROM document d
                              JOIN snapshot sn ON sn.id = d.snapshot_id
                             WHERE d.source_text_id = c.id
                               AND sn.kind = 'branch_head'
                          )
                    ORDER BY c.last_used_at, c.id
                    LIMIT $int4
                      FOR UPDATE OF s SKIP LOCKED
                 )
             AND EXISTS (
                   SELECT 1
                     FROM source_text c2
                    WHERE c2.id = sts.source_text_id
                      AND c2.last_used_at < now() - make_interval(secs => $float8)
                 )""".command

  val abandonExpiredUploads: Command[Void] =
    sql"""UPDATE index_upload
             SET state = 'abandoned'
           WHERE state = 'awaiting_upload'
             AND expires_at < now()""".command

  /** Returns one row per upload whose list it dropped. */
  val dropFinishedDependencyLists: Query[Void, UploadId] =
    sql"""WITH finished AS (
            SELECT iu.id
              FROM index_upload iu
              LEFT JOIN ingest_job j ON j.upload_id = iu.id
             WHERE iu.has_dependency_list
               AND (iu.state = 'abandoned' OR j.status IN ('ready', 'failed'))
          ),
          dropped AS (
            DELETE FROM index_upload_dependency d
             USING finished f
             WHERE d.upload_id = f.id
         RETURNING d.upload_id
          )
          SELECT DISTINCT upload_id FROM dropped""".query(Codecs.uploadId)

  /** Null again is "not known", which nobody asks once the job is finished. */
  val dropFinishedUntrackedLists: Command[Void] =
    sql"""UPDATE index_upload iu
             SET untracked_paths = NULL
           WHERE iu.untracked_paths IS NOT NULL
             AND (iu.state = 'abandoned'
                  OR EXISTS (SELECT 1 FROM ingest_job j
                              WHERE j.upload_id = iu.id AND j.status IN ('ready', 'failed')))""".command

  val dropFinishedAliases: Command[Void] =
    sql"""DELETE FROM index_upload_alias a
           USING index_upload iu
           WHERE iu.id = a.upload_id
             AND (iu.state = 'abandoned'
                  OR EXISTS (SELECT 1 FROM ingest_job j
                              WHERE j.upload_id = iu.id AND j.status IN ('ready', 'failed')))""".command

  val pruneExpiredOAuthAttempts: Command[Void] =
    sql"""DELETE FROM oauth_attempt
           WHERE expires_at < now()""".command

  val pruneExpiredSessions: Command[Double] =
    sql"""DELETE FROM session
           WHERE expires_at < now() - make_interval(secs => $float8)""".command
}
