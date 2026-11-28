package horizon.api.datasources

import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Resource}
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.Bridge
import horizon.db.{Codecs, SymbolId}
import horizon.scip.Digest128

/** `Symbol.relationships` (spec §6): every outgoing edge from one symbol, deduplicated
  * across every ready, visible snapshot it was recorded in. Batched by `from_symbol_id`
  * for the same reason [[SymbolDefinitionsDataSource]] is.
  */
final case class RelationshipRow(hash: Digest128, text: String, flags: Int)

final case class SymbolRelationshipsRequest(symbolId: SymbolId)
    extends Request[Throwable, List[RelationshipRow]]

object SymbolRelationshipsDataSource {

  def live(
      pool: Resource[IO, Session[IO]]
  )(using IORuntime): DataSource[Any, SymbolRelationshipsRequest] =
    DataSource.fromFunctionBatchedZIO("SymbolRelationships") {
      (requests: Chunk[SymbolRelationshipsRequest]) =>
        val ids = requests.map(_.symbolId).toList.distinct
        Bridge
          .task(fetch(pool, ids))
          .map(byId => requests.map(request => byId.getOrElse(request.symbolId, Nil)))
    }

  private def fetch(
      pool: Resource[IO, Session[IO]],
      ids: List[SymbolId]
  ): IO[Map[SymbolId, List[RelationshipRow]]] =
    if ids.isEmpty then IO.pure(Map.empty)
    else
      pool
        .use(session => session.execute(Statements.relationships(ids.size))(ids))
        .map(_.groupMap(_._1)(_._2))

  private object Statements {
    private val rowDecoder: skunk.Decoder[(SymbolId, RelationshipRow)] =
      (Codecs.symbolId *: Codecs.digest128 *: text *: int4).map {
        case (fromSymbolId, hash, symbolText, flags) =>
          fromSymbolId -> RelationshipRow(hash, symbolText, flags)
      }

    // Two-stage grouping, same shape as the unbatched query but windowed per
    // `from_symbol_id` instead of capped by one flat `LIMIT`: first aggregate
    // `bit_or(flags)` per (from, to) pair, then rank and cap each `from_symbol_id`'s own
    // 200 rows — a flat `LIMIT` on the batched `IN (...)` would otherwise cap the whole
    // batch, not each symbol.
    def relationships(size: Int): skunk.Query[List[SymbolId], (SymbolId, RelationshipRow)] =
      sql"""SELECT from_symbol_id, symbol_hash, symbol_text, flags
              FROM (
                SELECT from_symbol_id, symbol_hash, symbol_text, flags,
                       row_number() OVER (
                         PARTITION BY from_symbol_id ORDER BY symbol_hash
                       ) AS rn
                  FROM (
                    SELECT sr.from_symbol_id, sym.id AS to_id, sym.symbol_hash, sym.symbol_text,
                           bit_or(sr.flags)::int AS flags
                      FROM symbol_relationship sr
                      JOIN symbol sym ON sym.id = sr.to_symbol_id
                      JOIN snapshot s ON s.id = sr.snapshot_id
                      JOIN repo r ON r.id = s.repo_id
                     WHERE sr.from_symbol_id IN (${Codecs.symbolId.list(size)})
                       AND s.status = 'ready' AND r.visibility <> 'private'
                     GROUP BY sr.from_symbol_id, sym.id, sym.symbol_hash, sym.symbol_text
                  ) grouped
              ) ranked
             WHERE rn <= 200
             ORDER BY from_symbol_id, symbol_hash"""
        .query(rowDecoder)
  }
}
