package horizon.resolution

/** Which snapshots resolution reads across repositories (spec §2 step 3), as SQL.
  *
  * A repository's `ready` default-branch head and its releases. A feature branch's head is
  * not one, or two unrelated pull requests touching the same symbol would resolve into
  * each other. A snapshot is a release when its `kind` is `release` or it carries a
  * `release_ref` (ADR 0050), so `kind = 'release'` alone no longer finds every release:
  * every statement that asks spells it through here.
  *
  * The database's `resolvable_snapshot` view is the same rule, for the views that read
  * package aliases (ADR 0051).
  */
object ResolvableSnapshots {

  /** A predicate over snapshot alias `snapshot` and its repository's alias `repo`. The
    * caller filters `status = 'ready'` itself.
    */
  def read(snapshot: String, repo: String): String =
    s"""($snapshot.kind = 'release'
         OR $snapshot.release_ref IS NOT NULL
         OR $snapshot.ref = 'refs/heads/' || $repo.default_branch)"""

  /** An `ORDER BY` term that puts a default branch's head before any release. Followed by
    * `indexed_at DESC`, it is the order ADR 0050 decision 6 keeps releases by: a release is
    * read for a package only when no default branch's head, and no release indexed later,
    * provides it.
    */
  def headFirst(snapshot: String, repo: String): String =
    s"""($snapshot.kind = 'branch_head'
         AND $snapshot.ref = 'refs/heads/' || $repo.default_branch) DESC"""
}
