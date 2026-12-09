package horizon.ingest

import cats.effect.IO
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.db.{Codecs, SnapshotId}
import horizon.scip.RepoId

/** Retires the snapshot of a ref GHE says is finished: a closed pull request's, a deleted
  * branch's (ADR 0028).
  *
  * A snapshot is superseded only by a newer one on its own ref, so the last snapshot of a
  * ref that will never upload again would stay `ready` for good. Retiring it marks it
  * `superseded`, which every read already leaves out, and `SnapshotGc`'s next pass deletes
  * it with its objects, as it does any superseded snapshot off the default branch. One
  * that carries a release stops being a head and stays, as that release ([[HeadEnding]],
  * ADR 0050).
  *
  * Like everything else GHE's webhook may do (ADR 0021), this can only take away: a
  * delivery replayed after the pull request was reopened costs that ref its snapshot until
  * its next upload. Two things it never takes, whatever the delivery names: the head of
  * the default branch, which is what the repository is to every other one (ADR 0027), and
  * a `release`.
  *
  * A row is addressed the way it is known (ADR 0023): by its own id once the caller has
  * found it through GHE's ([[retireRow]]), by name only while it has no GHE id
  * ([[retireNamed]]).
  */
final class RefRetirement private (session: Session[IO]) {

  /** The snapshots that stopped being the ref's head: its `ready` one, if it had one. */
  def retireRow(repo: RepoId, ref: String): IO[List[SnapshotId]] =
    session.execute(RefRetirementStatements.retireRow)((repo, ref))

  /** [[retireRow]] for the row called `org/name`, if it has no GHE id yet. */
  def retireNamed(org: String, name: String, ref: String): IO[List[SnapshotId]] =
    session.execute(RefRetirementStatements.retireNamed)(((org, name), ref))
}

object RefRetirement {
  def sql(session: Session[IO]): RefRetirement = new RefRetirement(session)
}

private object RefRetirementStatements {

  private def retire[A](target: Fragment[A]): Query[(A, String), SnapshotId] =
    sql"""UPDATE snapshot s
             SET #${HeadEnding.set("s")}
            FROM repo r
           WHERE r.id = s.repo_id
             AND $target
             AND s.ref = $text
             AND s.kind = 'branch_head'
             AND s.status = 'ready'
             AND s.ref <> 'refs/heads/' || r.default_branch
          RETURNING s.id""".query(Codecs.snapshotId)

  val retireRow: Query[(RepoId, String), SnapshotId] =
    retire(sql"r.id = ${Codecs.repoId}")

  val retireNamed: Query[((String, String), String), SnapshotId] =
    retire(
      sql"""lower(r.ghe_org) = lower($text) AND lower(r.ghe_name) = lower($text)
            AND r.ghe_repo_id IS NULL"""
    )
}
