package horizon.api

import cats.effect.IO
import skunk.Fragment
import skunk.codec.all.*
import skunk.data.Arr
import skunk.implicits.*
import zio.query.ZQuery

import horizon.db.{Codecs, DependencyScope}
import horizon.resolution.VersionOrder

/** `packageDependents` (ADR 0036): which repositories' builds resolve a package at the
  * versions asked about, answered from each repository's default branch, the one snapshot
  * per repository ADR 0027 takes across repositories.
  *
  * The versions are picked in Scala, with `VersionOrder`, from the package's handful of
  * `package` rows; Postgres then does everything that touches repositories, so that ACL
  * filtering and both counts stay in SQL (spec §5, ADR 0013).
  */
object DependentsResolver {

  def packageDependents(
      args: PackageDependentsArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, PackageDependentConnection] =
    ViewerContext.access.flatMap { access =>
      ZQuery.fromZIO(Bridge.task(fetch(env, access, args))(using env.resources.runner))
    }

  /** Horizon names a Maven package as a symbol's coordinates do, `maven/<group>/<artifact>`
    * (notes §9); an advisory names it `<group>:<artifact>`. Either is accepted.
    */
  def packageName(name: String): String = {
    val trimmed = name.trim
    trimmed.split(':') match {
      case Array(group, artifact)
          if !trimmed.contains('/') && group.nonEmpty && artifact.nonEmpty =>
        s"maven/$group/$artifact"
      case _ => trimmed
    }
  }

  /** The versions of a package `args` asks about, of those Horizon has rows for. */
  def matching(versions: List[String], args: PackageDependentsArgs): List[String] =
    args.version match {
      case Some(exact) => versions.filter(VersionOrder.compare(_, exact) == 0)
      case None        =>
        versions.filter(v =>
          args.atLeast.forall(VersionOrder.compare(v, _) >= 0) &&
            args.below.forall(VersionOrder.compare(v, _) < 0)
        )
    }

  private def validate(args: PackageDependentsArgs): IO[Unit] =
    for {
      _ <- IO.raiseWhen(packageName(args.name).isEmpty)(GraphQLError("name must not be empty"))
      _ <- IO.raiseWhen(args.version.isDefined && (args.atLeast.isDefined || args.below.isDefined))(
             GraphQLError("pass either version or a range (atLeast, below), not both")
           )
    } yield ()

  private def fetch(
      env: Env,
      access: RepoAccess,
      args: PackageDependentsArgs
  ): IO[PackageDependentConnection] = {
    val pageSize = Pagination.pageSize(args.first)
    val after    = args.after.flatMap(Pagination.decodeCursor).getOrElse(0L)
    validate(args) *> env.resources.pool.use { session =>
      for {
        rows    <- session.execute(Statements.versions)(packageName(args.name))
        wanted   = matching(rows.map(_._2), args).toSet
        ids      = Arr.fromFoldable(rows.collect { case (id, v) if wanted(v) => id })
        excluded = Arr.fromFoldable(
                     args.excludeScopes.getOrElse(Nil).map(Mappings.dependencyScope(_).wireName)
                   )
        page         <- session.execute(Statements.page)((ids, excluded, access, after, pageSize + 1))
        counts       <- session.unique(Statements.counts)((ids, excluded, access, access))
        (nodes, more) = Pagination.splitOverfetch(page, pageSize)
      } yield PackageDependentConnection(
        nodes = nodes.map(_.dependent),
        pageInfo = Pagination.pageInfo(nodes, more, args.after)(_.snapshotId),
        repositoryCount = counts._1,
        repositoriesWithoutDependencyList = counts._2
      )
    }
  }

  private final case class Row(snapshotId: Long, dependent: PackageDependent)

  private object Statements {

    /** As `SymbolReferencesDataSource` spells it (ADR 0027). */
    private val DefaultBranchHead: String =
      "s.kind = 'branch_head' AND s.ref = 'refs/heads/' || r.default_branch"

    val versions: skunk.Query[String, (Long, String)] =
      sql"SELECT id, version FROM package WHERE name = $text".query(int8 *: text)

    /** A dependency in an excluded scope is left out; one with no scope never is, since
      * nothing says where the build put it.
      */
    private val NotExcluded: Fragment[Arr[String]] =
      sql"(sd.scope IS NULL OR sd.scope <> ALL(${_text}))"

    /** One row per default-branch snapshot, keyed by its id for the cursor. The versions
      * and their scopes are two arrays in one order, `''` for no scope.
      */
    val page: skunk.Query[(Arr[Long], Arr[String], RepoAccess, Long, Int), Row] =
      sql"""SELECT s.id, r.ghe_org, r.ghe_name, s.commit_sha, s.ref, s.indexed_at,
                   array_agg(p.version ORDER BY p.version),
                   array_agg(coalesce(sd.scope, '') ORDER BY p.version)
              FROM snapshot_dependency sd
              JOIN package p  ON p.id = sd.package_id
              JOIN snapshot s ON s.id = sd.snapshot_id
              JOIN repo r     ON r.id = s.repo_id
             WHERE sd.package_id = ANY(${_int8})
               AND $NotExcluded
               AND s.status = 'ready'
               AND #$DefaultBranchHead
               AND ${RepoAccess.visible("r")}
               AND s.id > $int8
             GROUP BY s.id, r.ghe_org, r.ghe_name, s.commit_sha, s.ref, s.indexed_at
             ORDER BY s.id
             LIMIT $int4"""
        .query(int8 *: text *: text *: text *: text *: Codecs.instant.opt *: _text *: _text)
        .map { case (id, owner, name, commit, ref, indexedAt, versions, scopes) =>
          val resolved =
            versions.flattenTo(List).zip(scopes.flattenTo(List)).map { (version, scope) =>
              ResolvedVersion(
                version,
                DependencyScope.fromWireName(scope).toOption.map(Mappings.dependencyScope)
              )
            }
          Row(id, PackageDependent(owner, name, commit, ref, indexedAt, resolved))
        }

    /** `(repositories that depend, repositories without a list)`, both as the viewer sees
      * them.
      */
    val counts: skunk.Query[(Arr[Long], Arr[String], RepoAccess, RepoAccess), (Int, Int)] =
      sql"""SELECT
              (SELECT count(DISTINCT r.id)::int
                 FROM snapshot_dependency sd
                 JOIN snapshot s ON s.id = sd.snapshot_id
                 JOIN repo r     ON r.id = s.repo_id
                WHERE sd.package_id = ANY(${_int8})
                  AND $NotExcluded
                  AND s.status = 'ready'
                  AND #$DefaultBranchHead
                  AND ${RepoAccess.visible("r")}),
              (SELECT count(*)::int
                 FROM repo r
                WHERE ${RepoAccess.visible("r")}
                  AND NOT EXISTS (
                      SELECT 1 FROM snapshot s
                       WHERE s.repo_id = r.id
                         AND s.status = 'ready'
                         AND #$DefaultBranchHead
                         AND s.has_dependency_list
                  ))"""
        .query(int4 *: int4)
  }
}
