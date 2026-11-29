package horizon.api.datasources

import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.{Bridge, ImplementationsArgs, Pagination, RepoAccess}
import horizon.db.{Codecs, SymbolId}
import horizon.scip.Digest128

final case class ImplementorsPage(page: List[SymbolId], hasMore: Boolean)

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
  )(using IORuntime): DataSource[Any, SymbolImplementationsRequest] =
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
    // (spec §3: "walking a type hierarchy over Relationship.is_implementation, which a
    // Postgres recursive CTE handles adequately at the depths real Java hierarchies reach").
    // Bounded at depth 32 and cycle-checked via `visited` so malformed/cyclic edges can
    // never loop infinitely. An implementor is kept if any repository other than the
    // excluded one declares the edge — the walk itself goes through every repository the
    // viewer can read, so excluding one never cuts a hierarchy that passes through it.
    def implementors(size: Int): skunk.Query[
      (List[Digest128], RepoAccess, RepoAccess, Long, ExcludedRepository, Int),
      (Digest128, SymbolId)
    ] =
      sql"""WITH RECURSIVE seed AS (
              SELECT DISTINCT symbol_key AS root_key
                FROM symbol
               WHERE symbol_key IN (${Codecs.digest128.list(size)})
            ),
            walk(root_key, current_key, impl_id, repo_key, depth, visited) AS (
              SELECT seed.root_key,
                     from_sym.symbol_key,
                     from_sym.id,
                     lower(r.ghe_org || '/' || r.ghe_name),
                     1,
                     ARRAY[seed.root_key, from_sym.symbol_key]
                FROM seed
                JOIN symbol to_sym ON to_sym.symbol_key = seed.root_key
                JOIN symbol_relationship sr ON sr.to_symbol_id = to_sym.id AND (sr.flags & 2) <> 0
                JOIN snapshot s ON s.id = sr.snapshot_id AND s.status = 'ready'
                JOIN repo r ON r.id = s.repo_id AND ${RepoAccess.visible("r")}
                JOIN symbol from_sym ON from_sym.id = sr.from_symbol_id
               WHERE from_sym.symbol_key <> seed.root_key
              UNION ALL
              SELECT walk.root_key,
                     from_sym.symbol_key,
                     from_sym.id,
                     lower(r.ghe_org || '/' || r.ghe_name),
                     walk.depth + 1,
                     walk.visited || from_sym.symbol_key
                FROM walk
                JOIN symbol to_sym ON to_sym.symbol_key = walk.current_key
                JOIN symbol_relationship sr ON sr.to_symbol_id = to_sym.id AND (sr.flags & 2) <> 0
                JOIN snapshot s ON s.id = sr.snapshot_id AND s.status = 'ready'
                JOIN repo r ON r.id = s.repo_id AND ${RepoAccess.visible("r")}
                JOIN symbol from_sym ON from_sym.id = sr.from_symbol_id
               WHERE walk.depth < 32
                 AND NOT (from_sym.symbol_key = ANY(walk.visited))
            )
            SELECT root_key, impl_id
              FROM (
                SELECT root_key, impl_id,
                       row_number() OVER (PARTITION BY root_key ORDER BY impl_id) AS rn
                  FROM (
                    SELECT DISTINCT root_key, impl_id
                      FROM walk
                     WHERE impl_id > $int8
                       AND repo_key IS DISTINCT FROM ${text.opt}
                  ) distinct_pairs
              ) ranked
             WHERE rn <= $int4
             ORDER BY root_key, impl_id"""
        .query(Codecs.digest128 *: Codecs.symbolId)
  }
}
