package horizon.api

import cats.effect.IO
import cats.syntax.all.*
import skunk.codec.all.*
import skunk.implicits.*
import zio.query.ZQuery

import horizon.db.*
import horizon.scip.RepoId

final case class Repository(
    owner: String,
    name: String,
    defaultBranch: String,
    visibility: GqlVisibility,
    snapshot: SnapshotArgs => ZQuery[ViewerContext, Throwable, Option[Snapshot]],
    nearestSnapshot: NearestSnapshotArgs => ZQuery[ViewerContext, Throwable, Option[Snapshot]],
    snapshots: SnapshotsArgs => ZQuery[ViewerContext, Throwable, SnapshotConnection]
)

private final case class RepoRow(
    id: RepoId,
    org: String,
    name: String,
    defaultBranch: String,
    visibility: Visibility
)

object RepositoryResolver {

  def build(row: RepoRow, env: Env): Repository =
    Repository(
      owner = row.org,
      name = row.name,
      defaultBranch = row.defaultBranch,
      visibility = Mappings.visibility(row.visibility),
      snapshot = args => snapshotQuery(row, args, env),
      nearestSnapshot = args => nearestSnapshotQuery(row, args, env),
      snapshots = args => snapshotsQuery(row, args, env)
    )

  def repository(
      args: RepositoryArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[Repository]] =
    ViewerContext.access.flatMap { access =>
      ZQuery
        .fromZIO(Bridge.task(fetchOne(env, args.owner, args.name))(using env.resources.runner))
        .map(_.filter(row => access.allows(row.id, row.visibility)).map(build(_, env)))
    }

  /** Spec §6's "mandatory Relay cursor pagination", filtered by the viewer's
    * [[RepoAccess]] in SQL (spec §5).
    */
  def repositories(
      args: RepositoriesArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, RepositoryConnection] =
    ViewerContext.access.flatMap { access =>
      ZQuery
        .fromZIO(Bridge.task(fetchPage(env, access, args))(using env.resources.runner))
        .map { case (page, hasMore) =>
          RepositoryConnection(
            page.map(build(_, env)),
            Pagination.pageInfo(page, hasMore, args.after)(_.id.value)
          )
        }
    }

  /** The snapshot of `owner/name` at `revision`, as `repository { snapshot }` finds it,
    * for a caller that needs the row and not the GraphQL type: nothing for a repository
    * the viewer cannot read, the same as for one that is not there.
    */
  def snapshotAt(
      owner: String,
      name: String,
      revision: Option[String],
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[SnapshotRow]] =
    ViewerContext.access.flatMap { access =>
      ZQuery.fromZIO(
        Bridge.task(
          fetchOne(env, owner, name)
            .map(_.filter(row => access.allows(row.id, row.visibility)))
            .flatMap(_.flatTraverse(fetchSnapshot(env, _, revision)))
        )(using env.resources.runner)
      )
    }

  private def fetchOne(env: Env, owner: String, name: String): IO[Option[RepoRow]] =
    env.resources.pool.use(session => session.option(Statements.byOwnerAndName)((owner, name)))

  private def fetchPage(
      env: Env,
      access: RepoAccess,
      args: RepositoriesArgs
  ): IO[(List[RepoRow], Boolean)] = {
    val pageSize = Pagination.pageSize(args.first)
    val after    = args.after.flatMap(Pagination.decodeCursor).getOrElse(-1L)
    val escaped  = args.query.map(escapeLike)
    env.resources.pool
      .use(session =>
        session.execute(Statements.page)((access, after, escaped, escaped, pageSize + 1))
      )
      .map(rows => Pagination.splitOverfetch(rows, pageSize))
  }

  // A literal `%` or `_` in a repo name search (e.g. "foo_bar") must match literally, not
  // act as an ILIKE wildcard — same escaping SymbolSearch applies to its own ILIKE input.
  private def escapeLike(raw: String): String =
    raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

  private def snapshotQuery(
      repo: RepoRow,
      args: SnapshotArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[Snapshot]] =
    ZQuery
      .fromZIO(Bridge.task(fetchSnapshot(env, repo, args.revision))(using env.resources.runner))
      .map(_.map(SnapshotResolver.build(_, env)))

  private def fetchSnapshot(
      env: Env,
      repo: RepoRow,
      revision: Option[String]
  ): IO[Option[SnapshotRow]] =
    env.resources.pool
      .use { session =>
        revision match {
          case Some(rev) =>
            // Spec §6: `revision` accepts a commit SHA, short branch name, short tag name,
            // or full git ref (`refs/heads/...`, `refs/tags/...`).
            // A tag also names the head that carries its release (ADR 0050).
            session.option(Statements.snapshotByRevision)(
              (repo.id, rev, rev, s"refs/heads/$rev", s"refs/tags/$rev", rev, s"refs/tags/$rev")
            )
          case None =>
            session.option(Statements.snapshotByRef)((repo.id, s"refs/heads/${repo.defaultBranch}"))
        }
      }
      .map(_.map(toSnapshotRow(repo, _)))

  /** ADR 0010: the first of `args.commits`, in the caller's order, that has a ready
    * snapshot — so an editor finds the newest indexed ancestor of its checkout in one
    * round trip, with no commit graph kept on this side. A commit has one snapshot
    * (ADR 0049).
    */
  private def nearestSnapshotQuery(
      repo: RepoRow,
      args: NearestSnapshotArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[Snapshot]] =
    ZQuery
      .fromZIO(Bridge.task(fetchNearest(env, repo, args.commits))(using env.resources.runner))
      .map(_.map(SnapshotResolver.build(_, env)))

  private def fetchNearest(
      env: Env,
      repo: RepoRow,
      commits: List[String]
  ): IO[Option[SnapshotRow]] = {
    val wanted = commits.map(_.toLowerCase).distinct
    if commits.size > NearestSnapshotArgs.MaxCommits then
      IO.raiseError(
        GraphQLError(s"nearestSnapshot accepts at most ${NearestSnapshotArgs.MaxCommits} commits")
      )
    else if wanted.isEmpty then IO.pure(None)
    else
      env.resources.pool
        .use(session =>
          session.execute(Statements.snapshotsAtCommits(wanted.size))((repo.id, wanted))
        )
        .map { rows =>
          // Rows come newest-indexed first, so the first row per commit is the one to keep.
          val byCommit = rows.reverse.map(row => row.commitSha.toLowerCase -> row).toMap
          wanted.collectFirst(Function.unlift(byCommit.get)).map(toSnapshotRow(repo, _))
        }
  }

  private def snapshotsQuery(
      repo: RepoRow,
      args: SnapshotsArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, SnapshotConnection] =
    ZQuery
      .fromZIO(Bridge.task(fetchSnapshots(env, repo, args))(using env.resources.runner))
      .map { case (page, hasMore) =>
        SnapshotConnection(
          page.map(row => SnapshotResolver.build(toSnapshotRow(repo, row), env)),
          Pagination.pageInfo(page, hasMore, args.after)(_.snapshotId.value)
        )
      }

  private def fetchSnapshots(
      env: Env,
      repo: RepoRow,
      args: SnapshotsArgs
  ): IO[(List[SnapshotRowData], Boolean)] = {
    val pageSize = Pagination.pageSize(args.first)
    val after    = args.after.flatMap(Pagination.decodeCursor).getOrElse(Long.MaxValue)
    env.resources.pool
      .use(session => session.execute(Statements.snapshotsPage)((repo.id, after, pageSize + 1)))
      .map(rows => Pagination.splitOverfetch(rows, pageSize))
  }

  /** The raw columns every snapshot-producing statement selects; turned into the
    * `SnapshotRow` `SnapshotResolver` consumes once the owning repo (already in hand) is
    * attached — see [[toSnapshotRow]].
    */
  private final case class SnapshotRowData(
      snapshotId: SnapshotId,
      commitSha: String,
      ref: String,
      kind: SnapshotKind,
      releaseRef: Option[String],
      tools: List[ToolInfo],
      indexedAt: Option[java.time.Instant],
      sentinelRatio: Option[Double]
  )

  private def toSnapshotRow(repo: RepoRow, data: SnapshotRowData): SnapshotRow =
    SnapshotRow(
      id = data.snapshotId,
      repoId = repo.id,
      repoOrg = repo.org,
      repoName = repo.name,
      commitSha = data.commitSha,
      ref = data.ref,
      kind = data.kind,
      releaseRef = data.releaseRef,
      tools = data.tools,
      indexedAt = data.indexedAt,
      sentinelRatio = data.sentinelRatio
    )

  private object Statements {
    private val repoRowDecoder: skunk.Decoder[RepoRow] =
      (Codecs.repoId *: text *: text *: text *: Codecs.visibility).map {
        case (id, org, name, defaultBranch, visibility) =>
          RepoRow(id, org, name, defaultBranch, visibility)
      }

    val byOwnerAndName: skunk.Query[(String, String), RepoRow] =
      sql"""SELECT id, ghe_org, ghe_name, default_branch, visibility FROM repo
             WHERE lower(ghe_org) = lower($text) AND lower(ghe_name) = lower($text)"""
        .query(repoRowDecoder)

    // `args.query` is bound twice — once for the `IS NULL` short-circuit, once for the
    // `ILIKE` — because each `$hole` in the interpolator is its own parameter slot; skunk
    // has no way to know two of them are "the same value" without being told twice.
    val page: skunk.Query[(RepoAccess, Long, Option[String], Option[String], Int), RepoRow] =
      sql"""SELECT id, ghe_org, ghe_name, default_branch, visibility FROM repo
             WHERE ${RepoAccess.visible("repo")}
               AND id > $int8
               AND (${text.opt} IS NULL
                    OR (ghe_org || '/' || ghe_name) ILIKE '%' || ${text.opt} || '%' ESCAPE '\')
             ORDER BY id
             LIMIT $int4"""
        .query(repoRowDecoder)

    private val snapshotRowDecoder: skunk.Decoder[SnapshotRowData] =
      (Codecs.snapshotId *: text *: text *: Codecs.snapshotKind *: SnapshotColumns.decoder *:
        Codecs.instant.opt *: float8.opt).map {
        case (id, commitSha, ref, kind, (releaseRef, tools), indexedAt, sentinelRatio) =>
          SnapshotRowData(id, commitSha, ref, kind, releaseRef, tools, indexedAt, sentinelRatio)
      }

    private val snapshotColumns: String =
      s"s.id, s.commit_sha, s.ref, s.kind, ${SnapshotColumns.of("s")}, s.indexed_at, s.sentinel_ratio"

    val snapshotByRevision: skunk.Query[
      (RepoId, String, String, String, String, String, String),
      SnapshotRowData
    ] =
      sql"""SELECT #$snapshotColumns
              FROM snapshot s
             WHERE repo_id = ${Codecs.repoId} AND status = 'ready'
               AND (commit_sha = $text OR ref IN ($text, $text, $text)
                    OR release_ref IN ($text, $text))
             ORDER BY indexed_at DESC NULLS LAST
             LIMIT 1"""
        .query(snapshotRowDecoder)

    val snapshotByRef: skunk.Query[(RepoId, String), SnapshotRowData] =
      sql"""SELECT #$snapshotColumns
              FROM snapshot s
             WHERE repo_id = ${Codecs.repoId} AND status = 'ready' AND ref = $text
             ORDER BY indexed_at DESC NULLS LAST
             LIMIT 1"""
        .query(snapshotRowDecoder)

    def snapshotsAtCommits(size: Int): skunk.Query[(RepoId, List[String]), SnapshotRowData] =
      sql"""SELECT #$snapshotColumns
              FROM snapshot s
             WHERE repo_id = ${Codecs.repoId} AND status = 'ready'
               AND lower(commit_sha) IN (${text.list(size)})
             ORDER BY indexed_at DESC NULLS LAST, id DESC"""
        .query(snapshotRowDecoder)

    val snapshotsPage: skunk.Query[(RepoId, Long, Int), SnapshotRowData] =
      sql"""SELECT #$snapshotColumns
              FROM snapshot s
             WHERE repo_id = ${Codecs.repoId} AND status = 'ready' AND id < $int8
             ORDER BY id DESC
             LIMIT $int4"""
        .query(snapshotRowDecoder)
  }
}
