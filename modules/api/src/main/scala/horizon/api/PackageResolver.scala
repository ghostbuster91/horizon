package horizon.api

import cats.effect.IO
import skunk.codec.all.*
import skunk.implicits.*
import zio.query.ZQuery

/** Spec §7's onboarding queue: `unprovided_package`, the view that already does the
  * ranking in SQL (§7 requirement 2) — this is a thin Relay wrapper around it, not a
  * second implementation of the ranking.
  *
  * Ranked by `consumer_repos DESC`, so the keyset cursor has to carry both that and
  * `package_id` (the tie-break) — `Pagination`'s single-`Long` cursor only fits a list
  * that is itself ordered by the id, which this one deliberately is not.
  */
object PackageResolver {

  def unprovidedPackages(
      args: UnprovidedPackagesArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, UnprovidedPackageConnection] =
    ViewerContext.access.flatMap { access =>
      ZQuery.fromZIO(Bridge.task(fetch(env, access, args))(using env.resources.runner)).map {
        case (page, hasMore) =>
          UnprovidedPackageConnection(
            page.map(row =>
              UnprovidedPackage(
                Package(row.name, row.version),
                row.consumerSnapshots,
                row.consumerRepos
              )
            ),
            PageInfo(
              hasNextPage = hasMore,
              hasPreviousPage = args.after.isDefined,
              startCursor = page.headOption.map(r => encodeCursor(r.consumerRepos, r.packageId)),
              endCursor = page.lastOption.map(r => encodeCursor(r.consumerRepos, r.packageId))
            )
          )
      }
    }

  private def encodeCursor(consumerRepos: Int, packageId: Long): String =
    Pagination.encodeCursor(consumerRepos.toLong * 10_000_000_000L + packageId)

  /** Inverse of [[encodeCursor]]'s packing — not a general cursor, just enough to resume
    * `WHERE (consumer_repos, package_id) < (?, ?)` from where the previous page stopped.
    */
  private def decodeCursor(cursor: String): Option[(Int, Long)] =
    Pagination
      .decodeCursor(cursor)
      .map(packed => (packed / 10_000_000_000L).toInt -> packed % 10_000_000_000L)

  private final case class Row(
      packageId: Long,
      name: String,
      version: String,
      consumerSnapshots: Int,
      consumerRepos: Int
  )

  private def fetch(
      env: Env,
      access: RepoAccess,
      args: UnprovidedPackagesArgs
  ): IO[(List[Row], Boolean)] = {
    val pageSize              = Pagination.pageSize(args.first)
    val (afterRepos, afterId) = args.after.flatMap(decodeCursor).getOrElse((Int.MaxValue, -1L))
    env.resources.pool
      .use(session =>
        session.execute(Statements.page)(
          (access, access, afterRepos, afterRepos, afterId, pageSize + 1)
        )
      )
      .map(rows => Pagination.splitOverfetch(rows, pageSize))
  }

  private object Statements {
    private val rowDecoder: skunk.Decoder[Row] =
      (int8 *: text *: text *: int8 *: int8).map {
        case (id, name, version, consumerSnapshots, consumerRepos) =>
          Row(id, name, version, consumerSnapshots.toInt, consumerRepos.toInt)
      }

    // Spec §5: filter by the viewer's access in SQL before counting, so a private
    // repository they cannot read never contributes to `consumer_repos`/`consumer_snapshots`
    // or reveals a package only it consumes. Both consumer and provider sides filter, so
    // the onboarding queue agrees with what the viewer's navigation can reach (spec §7).
    // The JDK and Go's standard library are left out as the view leaves them out (V16).
    val page: skunk.Query[(RepoAccess, RepoAccess, Int, Int, Long, Int), Row] =
      sql"""WITH visible_unprovided AS (
              SELECT p.id                                AS package_id,
                     p.name,
                     p.version,
                     count(DISTINCT consumer.id)         AS consumer_snapshots,
                     count(DISTINCT consumer.repo_id)    AS consumer_repos
                FROM package p
                JOIN package_consumed_by pc ON pc.package_id = p.id
                JOIN snapshot consumer      ON consumer.id = pc.snapshot_id AND consumer.status = 'ready'
                JOIN repo consumer_repo     ON consumer_repo.id = consumer.repo_id
                                           AND ${RepoAccess.visible("consumer_repo")}
               WHERE p.name NOT IN ('jdk', 'github.com/golang/go/src')
                 AND NOT EXISTS (
                     SELECT 1
                       FROM package_provided_by pp
                       JOIN snapshot provider  ON provider.id = pp.snapshot_id AND provider.status = 'ready'
                       JOIN repo provider_repo ON provider_repo.id = provider.repo_id
                                              AND ${RepoAccess.visible("provider_repo")}
                      WHERE pp.package_id = p.id
                 )
               GROUP BY p.id, p.name, p.version
            )
            SELECT package_id, name, version, consumer_snapshots, consumer_repos
              FROM visible_unprovided
             WHERE consumer_repos < $int4
                OR (consumer_repos = $int4 AND package_id > $int8)
             ORDER BY consumer_repos DESC, package_id
             LIMIT $int4"""
        .query(rowDecoder)
  }
}
