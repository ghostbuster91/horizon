package horizon.ingest

import cats.effect.IO
import cats.syntax.all.*
import skunk.*
import skunk.codec.all.*
import skunk.data.Arr
import skunk.implicits.*

import horizon.db.{Codecs, SnapshotId}
import horizon.scip.RepoId

/** What a release publishes, as the job that marks it says (ADR 0050 decision 4). */
enum ReleaseClaim {

  /** Each package's name and version. They need not share a version: a repository that
    * publishes many artifacts, each at the version it last changed at, lists them all.
    */
  case Packages(packages: List[(String, String)])

  /** The short form for a repository of one version: every package the snapshot provides,
    * at this version.
    */
  case Version(version: String)
}

/** Marks a branch's head as a tag's release, without an index (ADR 0050 decision 4).
  *
  * A repository whose index does not depend on the ref uploads once per commit; its tag's
  * job, or its default branch's, then says that the commit's snapshot is the release. The
  * mark is given only where the snapshot's own index backs it: it has to provide every
  * package the release publishes, at that version. A branch job that ran before the
  * version was set wrote other versions, the mark is refused, and a tag's job uploads.
  *
  * Who may ask is the caller's to have settled (`IngestResolver.markRelease`). What it
  * tells this class is whether the mark comes from the default branch's own job, which may
  * mark only that branch's head.
  */
final class ReleaseMarks private (session: Session[IO]) {

  /** `true` when the commit's snapshot is `tag`'s release once this returns: it already
    * was, or it is a `ready` head of a branch (not a pull request's) that provides what
    * `claim` lists, and now carries the tag. `false` changes nothing.
    */
  def mark(
      repo: RepoId,
      commitSha: String,
      tag: String,
      claim: ReleaseClaim,
      defaultBranchOnly: Boolean
  ): IO[Boolean] =
    session.transaction.use { _ =>
      session.unique(ReleaseMarksStatements.isRelease)((repo, commitSha, tag, tag)).flatMap {
        case true  => IO.pure(true)
        case false =>
          setMark(repo, commitSha, tag, claim, defaultBranchOnly).flatMap {
            case None           => IO.pure(false)
            case Some(snapshot) =>
              session.execute(ReleaseTags.unmarkOthers)(snapshot) *>
                session.execute(ReleaseTags.supersedeOthers)(snapshot).as(true)
          }
      }
    }

  private def setMark(
      repo: RepoId,
      commitSha: String,
      tag: String,
      claim: ReleaseClaim,
      defaultBranchOnly: Boolean
  ): IO[Option[SnapshotId]] = {
    val head = (tag, repo, commitSha, defaultBranchOnly)
    claim match {
      // Nothing would have been checked.
      case ReleaseClaim.Packages(Nil)      => IO.none
      case ReleaseClaim.Packages(packages) =>
        val distinct = packages.distinct
        session.option(ReleaseMarksStatements.markProviding)(
          (head, Arr.fromFoldable(distinct.map(_._1)), Arr.fromFoldable(distinct.map(_._2)))
        )
      case ReleaseClaim.Version(version) =>
        session.option(ReleaseMarksStatements.markAtVersion)((head, version))
    }
  }
}

object ReleaseMarks {
  def sql(session: Session[IO]): ReleaseMarks = new ReleaseMarks(session)
}

private object ReleaseMarksStatements {

  val isRelease: Query[(RepoId, String, String, String), Boolean] =
    sql"""SELECT EXISTS (
            SELECT 1 FROM snapshot s
             WHERE s.repo_id = ${Codecs.repoId}
               AND s.commit_sha = lower($text)
               AND s.status = 'ready'
               AND (s.release_ref = $text OR (s.kind = 'release' AND s.ref = $text))
          )""".query(bool)

  /** The commit's snapshot, if it may carry a mark: a `ready` head of a branch, and of the
    * default branch when the default branch's job is asking. `(tag, repo, commit, default
    * branch only)`.
    */
  private val markHead: Fragment[(String, RepoId, String, Boolean)] =
    sql"""UPDATE snapshot s
             SET release_ref = $text
            FROM repo r
           WHERE r.id = s.repo_id
             AND s.repo_id = ${Codecs.repoId}
             AND s.commit_sha = lower($text)
             AND s.status = 'ready'
             AND s.kind = 'branch_head'
             AND s.ref NOT LIKE 'refs/pull/%'
             AND (NOT $bool OR s.ref = 'refs/heads/' || r.default_branch)"""

  /** Every listed package, at the listed version, is one the snapshot provides. */
  val markProviding
      : Query[((String, RepoId, String, Boolean), Arr[String], Arr[String]), SnapshotId] =
    sql"""$markHead
             AND NOT EXISTS (
                   SELECT 1
                     FROM unnest(${_text}, ${_text}) AS wanted(name, version)
                    WHERE NOT EXISTS (
                            SELECT 1
                              FROM package_provided_by pp
                              JOIN package p ON p.id = pp.package_id
                             WHERE pp.snapshot_id = s.id
                               AND p.name = wanted.name
                               AND p.version = wanted.version
                          )
                 )
          RETURNING s.id""".query(Codecs.snapshotId)

  /** The snapshot provides something, and nothing at another version. */
  val markAtVersion: Query[((String, RepoId, String, Boolean), String), SnapshotId] =
    sql"""$markHead
             AND EXISTS (SELECT 1 FROM package_provided_by pp WHERE pp.snapshot_id = s.id)
             AND NOT EXISTS (
                   SELECT 1
                     FROM package_provided_by pp
                     JOIN package p ON p.id = pp.package_id
                    WHERE pp.snapshot_id = s.id
                      AND p.version <> $text
                 )
          RETURNING s.id""".query(Codecs.snapshotId)
}
