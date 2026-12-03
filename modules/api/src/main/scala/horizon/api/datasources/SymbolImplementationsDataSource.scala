package horizon.api.datasources

import cats.effect.std.Dispatcher
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.{Bridge, ImplementationsArgs, Pagination, RepoAccess}
import horizon.db.{Codecs, SnapshotId, SymbolId}
import horizon.scip.Digest128

/** One implementor returned by [[SymbolImplementationsDataSource]].
  *
  * `fromSnapshot` is set for sentinel-package symbols (`. .` leaf/application repos), so
  * [[DefinitionDataSource]] resolves them locally in their owning snapshot rather than
  * dropping them at its sentinel stop; published symbols leave it `None` and resolve via
  * exact/approximate version lookup as before.
  */
final case class Implementor(symbolId: SymbolId, fromSnapshot: Option[SnapshotId])

final case class ImplementorsPage(page: List[Implementor], hasMore: Boolean)

final case class SymbolImplementationsRequest(
    symbolKey: Digest128,
    args: ImplementationsArgs,
    access: RepoAccess
) extends Request[Throwable, ImplementorsPage]

/** `Symbol.implementations` (spec §3, §6): transitive type-hierarchy walk over
  * `symbol_relationship` (`is_implementation` bit) via a Postgres recursive CTE joined on
  * `symbol_key` so implementations across library versions and multi-level hierarchies
  * (`Interface ← AbstractImpl ← ConcreteImpl`) are all discovered, while sentinel symbols
  * remain repo-isolated because their `symbol_key` is repo-scoped.
  */
object SymbolImplementationsDataSource {

  def live(
      pool: Resource[IO, Session[IO]]
  )(using Dispatcher[IO]): DataSource[Any, SymbolImplementationsRequest] =
    DataSource.fromFunctionBatchedZIO("SymbolImplementations") {
      (requests: Chunk[SymbolImplementationsRequest]) =>
        Bridge.task(resolveAll(pool, requests.toList)).map { byRequest =>
          requests
            .map(request => byRequest.getOrElse(request, ImplementorsPage(Nil, hasMore = false)))
        }
    }

  private def resolveAll(
      pool: Resource[IO, Session[IO]],
      requests: List[SymbolImplementationsRequest]
  ): IO[Map[SymbolImplementationsRequest, ImplementorsPage]] =
    pool.use { session =>
      requests
        .groupBy(request => (request.args, request.access))
        .toList
        .traverse { case ((args, access), group) =>
          resolveGroup(session, args, access, group.map(_.symbolKey).distinct)
        }
        .map(_.flatten.toMap)
    }

  private def resolveGroup(
      session: Session[IO],
      args: ImplementationsArgs,
      access: RepoAccess,
      keys: List[Digest128]
  ): IO[List[(SymbolImplementationsRequest, ImplementorsPage)]] = {
    val pageSize = Pagination.pageSize(args.first)
    val after    = args.after.flatMap(Pagination.decodeCursor).getOrElse(-1L)
    if keys.isEmpty then IO.pure(Nil)
    else
      session
        .execute(Statements.implementors(keys.size))(
          (
            keys,
            access,
            access,
            access,
            after,
            args.excludeRepository.flatMap(r => ExcludedRepository.of(r.owner, r.name)),
            pageSize + 1
          )
        )
        .map { rows =>
          val byRootKey = rows.groupMap(_._1)(_._2)
          keys.map { key =>
            val (page, hasMore) = Pagination.splitOverfetch(byRootKey.getOrElse(key, Nil), pageSize)
            SymbolImplementationsRequest(key, args, access) -> ImplementorsPage(page, hasMore)
          }
        }
  }

  private object Statements {
    // Recursive CTE walking `is_implementation` edges backwards across `symbol_key`
    // (spec §3). Uses `UNION` (not `UNION ALL`) over `(root_key, current_key)` so every
    // reachable symbol key is expanded at most once across snapshots, library versions,
    // diamonds, and cycles — preventing exponential row blowup. The walk itself passes
    // through every visible repository so `excludeRepository` never cuts a hierarchy
    // passing through the excluded repo; exclusions and sentinel-snapshot selection happen
    // once in `eligible`.
    def implementors(size: Int): skunk.Query[
      (List[Digest128], RepoAccess, RepoAccess, RepoAccess, Long, ExcludedRepository, Int),
      (Digest128, Implementor)
    ] =
      sql"""WITH RECURSIVE seed(root_key) AS (
              SELECT DISTINCT symbol_key
                FROM symbol
               WHERE symbol_key IN (${Codecs.digest128.list(size)})
            ),
            reachable(root_key, current_key) AS (
              SELECT seed.root_key, from_sym.symbol_key
                FROM seed
                JOIN symbol to_sym ON to_sym.symbol_key = seed.root_key
                JOIN symbol_relationship sr ON sr.to_symbol_id = to_sym.id AND (sr.flags & 2) <> 0
                JOIN snapshot s ON s.id = sr.snapshot_id AND s.status = 'ready'
                JOIN repo r ON r.id = s.repo_id AND ${RepoAccess.visible("r")}
                JOIN symbol from_sym ON from_sym.id = sr.from_symbol_id
               WHERE from_sym.symbol_key <> seed.root_key
              UNION
              SELECT reach.root_key, from_sym.symbol_key
                FROM reachable reach
                JOIN symbol to_sym ON to_sym.symbol_key = reach.current_key
                JOIN symbol_relationship sr ON sr.to_symbol_id = to_sym.id AND (sr.flags & 2) <> 0
                JOIN snapshot s ON s.id = sr.snapshot_id AND s.status = 'ready'
                JOIN repo r ON r.id = s.repo_id AND ${RepoAccess.visible("r")}
                JOIN symbol from_sym ON from_sym.id = sr.from_symbol_id
               WHERE from_sym.symbol_key <> reach.root_key
            ),
            eligible AS (
              SELECT DISTINCT ON (reach.root_key, from_sym.id)
                     reach.root_key,
                     from_sym.id AS impl_id,
                     CASE WHEN from_sym.is_sentinel_package THEN s.id ELSE NULL END AS impl_snapshot_id
                FROM reachable reach
                JOIN symbol from_sym ON from_sym.symbol_key = reach.current_key
                JOIN symbol_relationship sr ON sr.from_symbol_id = from_sym.id AND (sr.flags & 2) <> 0
                JOIN symbol to_sym ON to_sym.id = sr.to_symbol_id
                JOIN snapshot s ON s.id = sr.snapshot_id AND s.status = 'ready'
                JOIN repo r ON r.id = s.repo_id AND ${RepoAccess.visible("r")}
               WHERE from_sym.id > $int8
                 AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
                 AND (
                   to_sym.symbol_key = reach.root_key
                   OR EXISTS (
                     SELECT 1
                       FROM reachable prev
                      WHERE prev.root_key = reach.root_key
                        AND prev.current_key = to_sym.symbol_key
                   )
                 )
                 AND (
                   NOT from_sym.is_sentinel_package
                   OR EXISTS (
                     SELECT 1
                       FROM definition d
                      WHERE d.snapshot_id = s.id
                        AND d.symbol_id = from_sym.id
                   )
                 )
               ORDER BY reach.root_key,
                        from_sym.id,
                        (s.kind = 'release' OR s.ref = 'refs/heads/' || r.default_branch) DESC,
                        s.indexed_at DESC NULLS LAST,
                        s.id DESC
            )
            SELECT root_key, impl_id, impl_snapshot_id
              FROM (
                SELECT root_key, impl_id, impl_snapshot_id,
                       row_number() OVER (PARTITION BY root_key ORDER BY impl_id) AS rn
                  FROM eligible
              ) ranked
             WHERE rn <= $int4
             ORDER BY root_key, impl_id"""
        .query(Codecs.digest128 *: Codecs.symbolId *: Codecs.snapshotId.opt)
        .map { case (rootKey, implId, fromSnapshot) =>
          rootKey -> Implementor(implId, fromSnapshot)
        }
  }
}
