package horizon.api.datasources

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.Session
import skunk.codec.all.*
import skunk.data.Arr
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.{Bridge, ImplementationsArgs, Pagination, RepoAccess}
import horizon.db.{Codecs, SnapshotId, SymbolId}
import horizon.resolution.{ResolvableSnapshots, SymbolNames}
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

/** `Symbol.implementations` (spec §3, §6): a transitive walk over `symbol_relationship`
  * (the `is_implementation` bit) joined on `symbol_key`, so that implementations across
  * library versions and multi-level hierarchies (`Interface ← AbstractImpl ← ConcreteImpl`)
  * are all found, while sentinel symbols stay repo-isolated because their `symbol_key` is
  * repo-scoped.
  *
  * The walk takes each key under every name of its package (ADR 0051 decision 6): an
  * implementor compiled against `foo_2.13` implements the trait `foo_3` defines. It is one
  * recursive statement, and the names are a join inside it: `symbol_twin` pairs the rows
  * of one `name_key` whose packages are aliased, so no key is computed on the way and
  * nothing of the hierarchy leaves the database but the page asked for.
  */
object SymbolImplementationsDataSource {

  def live(
      pool: Resource[IO, Session[IO]]
  )(using Bridge.Runner): DataSource[Any, SymbolImplementationsRequest] =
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
      for {
        rows <- session.execute(Statements.implementors)(
                  (
                    (SymbolNames.hex(keys), access),
                    access,
                    after,
                    args.excludeRepository.flatMap(r => ExcludedRepository.of(r.owner, r.name)),
                    pageSize + 1
                  )
                )
        byRootKey = rows.groupMap(_._1)(_._2)
      } yield keys.map { key =>
        val (page, hasMore) = Pagination.splitOverfetch(byRootKey.getOrElse(key, Nil), pageSize)
        SymbolImplementationsRequest(key, args, access) -> ImplementorsPage(page, hasMore)
      }
  }

  private object Statements {

    /** Every key an edge may point at to count, for each root: the root and each of its
      * implementors, under all their names. `hop` is how a row's key was come by: 0 is a
      * symbol itself (the root, or what implements a key already here), 1 the same symbol
      * under a name aliased to its package, and 2 under a name aliased to one of those,
      * which is passed on only by a name that defines the symbol (decision 6: how a
      * consumer of one bundle sees the consumers of another, through the namespace's
      * package). So the implementors are the rows at hop 0 that are not the root.
      *
      * A root's own key is never an implementor of itself, whichever version the edge was
      * declared in. The walk passes through every visible repository, so that
      * `excludeRepository` never cuts a hierarchy passing through the excluded one;
      * exclusions happen once, in `eligible`.
      *
      * The two steps are one `LATERAL` subquery because a recursive term may name its own
      * table once. `UNION` drops a key reached twice the same way, which is also what ends
      * the walk in a hierarchy that loops.
      */
    private val walk: skunk.Fragment[(Arr[String], RepoAccess)] =
      sql"""target(root_key, key, hop) AS (
              SELECT roots.key, roots.key, 0 FROM ${SymbolNames.decoded} roots
              UNION
              SELECT t.root_key, step.key, step.hop
                FROM target t
               CROSS JOIN LATERAL (
                     SELECT from_sym.symbol_key AS key, 0 AS hop
                       FROM symbol to_sym
                       JOIN symbol_relationship sr
                         ON sr.to_symbol_id = to_sym.id AND (sr.flags & 2) <> 0
                       JOIN snapshot s ON s.id = sr.snapshot_id AND s.status = 'ready'
                       JOIN repo r ON r.id = s.repo_id AND ${RepoAccess.visible("r")}
                       JOIN symbol from_sym ON from_sym.id = sr.from_symbol_id
                      WHERE to_sym.symbol_key = t.key
                        AND from_sym.symbol_key <> t.root_key
                     UNION ALL
                     SELECT twin.twin_key, t.hop + 1
                       FROM symbol_twin twin
                      WHERE twin.key = t.key
                        AND (t.hop = 0 OR (t.hop = 1 AND ${SymbolNames.defined("t.key")}))
                   ) step
            )"""

    /** The implementors the walk reached, one row per symbol, paged. An implementor counts
      * through an edge of its own that points at one of its root's targets, in a snapshot
      * the viewer can read and outside the excluded repository; a sentinel one also has to
      * be defined in that snapshot, which is then where it resolves.
      *
      * It reads the edges the way the walk's step does, from each target to what points
      * at it, and those are exactly the implementors: the walk put a key at hop 0 for
      * every such edge, under the same conditions. So `target` is read once here. Going
      * from the implementors back to their targets joined `target` to itself by root, a
      * join the planner has no numbers for (a recursive table has no statistics), and for
      * one root that is every implementor with every target.
      */
    val implementors: skunk.Query[
      ((Arr[String], RepoAccess), RepoAccess, Long, ExcludedRepository, Int),
      (Digest128, Implementor)
    ] =
      sql"""WITH RECURSIVE $walk,
            eligible AS (
              SELECT DISTINCT ON (t.root_key, from_sym.id)
                     t.root_key,
                     from_sym.id AS impl_id,
                     CASE WHEN from_sym.is_sentinel_package THEN s.id ELSE NULL END AS impl_snapshot_id
                FROM target t
                JOIN symbol to_sym ON to_sym.symbol_key = t.key
                JOIN symbol_relationship sr ON sr.to_symbol_id = to_sym.id AND (sr.flags & 2) <> 0
                JOIN snapshot s ON s.id = sr.snapshot_id AND s.status = 'ready'
                JOIN repo r ON r.id = s.repo_id AND ${RepoAccess.visible("r")}
                JOIN symbol from_sym ON from_sym.id = sr.from_symbol_id
               WHERE from_sym.symbol_key <> t.root_key
                 AND from_sym.id > $int8
                 AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
                 AND (
                   NOT from_sym.is_sentinel_package
                   OR EXISTS (
                     SELECT 1
                       FROM definition d
                      WHERE d.snapshot_id = s.id
                        AND d.symbol_id = from_sym.id
                   )
                 )
               ORDER BY t.root_key,
                        from_sym.id,
                        #${ResolvableSnapshots.read("s", "r")} DESC,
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
