package horizon.api.datasources

import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.{Bridge, ImplementationsArgs, Pagination}
import horizon.db.{Codecs, SymbolId}

final case class ImplementorsPage(page: List[SymbolId], hasMore: Boolean)

final case class SymbolImplementationsRequest(symbolId: SymbolId, args: ImplementationsArgs)
    extends Request[Throwable, ImplementorsPage]

/** `Symbol.implementations` (spec §6): "what implements this," batched by `to_symbol_id`
  * the same way [[SymbolReferencesDataSource]] batches by `symbol_key` — grouped by `args`
  * first since the cursor/page size are plain `WHERE`/`LIMIT` values an `IN (...)` query
  * can't vary per symbol within one SQL round.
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
        .groupBy(_.args)
        .toList
        .traverse { case (args, group) =>
          resolveGroup(session, args, group.map(_.symbolId).distinct)
        }
        .map(_.flatten.toMap)
    }

  private def resolveGroup(
      session: Session[IO],
      args: ImplementationsArgs,
      ids: List[SymbolId]
  ): IO[List[(SymbolImplementationsRequest, ImplementorsPage)]] = {
    val pageSize = Pagination.pageSize(args.first)
    val after    = args.after.flatMap(Pagination.decodeCursor).getOrElse(-1L)
    if ids.isEmpty then IO.pure(Nil)
    else
      session.execute(Statements.implementors(ids.size))((ids, after, pageSize + 1)).map { rows =>
        val byToId = rows.groupMap(_._1)(_._2)
        ids.map { id =>
          val (page, hasMore) = Pagination.splitOverfetch(byToId.getOrElse(id, Nil), pageSize)
          SymbolImplementationsRequest(id, args) -> ImplementorsPage(page, hasMore)
        }
      }
  }

  private object Statements {
    // Distinctness first, then windowed per `to_symbol_id`: `DISTINCT` and
    // `row_number() OVER (...)` don't compose in one `SELECT`, so the dedup has to be its
    // own subquery before the per-symbol page cap is applied.
    def implementors(size: Int): skunk.Query[(List[SymbolId], Long, Int), (SymbolId, SymbolId)] =
      sql"""SELECT to_symbol_id, from_symbol_id
              FROM (
                SELECT to_symbol_id, from_symbol_id,
                       row_number() OVER (
                         PARTITION BY to_symbol_id ORDER BY from_symbol_id
                       ) AS rn
                  FROM (
                    SELECT DISTINCT sr.to_symbol_id, sr.from_symbol_id
                      FROM symbol_relationship sr
                      JOIN snapshot s ON s.id = sr.snapshot_id
                      JOIN repo r ON r.id = s.repo_id
                     WHERE sr.to_symbol_id IN (${Codecs.symbolId.list(size)})
                       AND (sr.flags & 2) <> 0
                       AND s.status = 'ready' AND r.visibility <> 'private'
                       AND sr.from_symbol_id > $int8
                  ) distinct_pairs
              ) ranked
             WHERE rn <= $int4
             ORDER BY to_symbol_id, from_symbol_id"""
        .query(Codecs.symbolId *: Codecs.symbolId)
  }
}
