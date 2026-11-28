package horizon.api.datasources

import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Resource}
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.Bridge
import horizon.db.{Codecs, DocumentId, SymbolId}

/** `Symbol.definitions` (spec §6): every exact, visible definition of one symbol, not just
  * the best one `Symbol.definition` resolves to. Batched by `symbol_id` for the same reason
  * [[SymbolMetaDataSource]] is — a view resolving `.definitions` on many `Symbol`s in one
  * response should not mean one `symbol_id = X` query per symbol.
  */
final case class DefinitionLocationRow(documentId: DocumentId, sl: Int, sc: Int, el: Int, ec: Int)

final case class SymbolDefinitionsRequest(symbolId: SymbolId)
    extends Request[Throwable, List[DefinitionLocationRow]]

object SymbolDefinitionsDataSource {

  /** Spec §6 doesn't paginate `.definitions` — this is the module's own defensive cap, the
    * same 200 the unbatched query used, just enforced per symbol via a window function
    * instead of a flat `LIMIT` (a flat `LIMIT` on a batched `IN (...)` query would cap the
    * whole batch at 200 rows total, not 200 per symbol).
    */
  def live(
      pool: Resource[IO, Session[IO]]
  )(using IORuntime): DataSource[Any, SymbolDefinitionsRequest] =
    DataSource.fromFunctionBatchedZIO("SymbolDefinitions") {
      (requests: Chunk[SymbolDefinitionsRequest]) =>
        val ids = requests.map(_.symbolId).toList.distinct
        Bridge
          .task(fetch(pool, ids))
          .map(byId => requests.map(request => byId.getOrElse(request.symbolId, Nil)))
    }

  private def fetch(
      pool: Resource[IO, Session[IO]],
      ids: List[SymbolId]
  ): IO[Map[SymbolId, List[DefinitionLocationRow]]] =
    if ids.isEmpty then IO.pure(Map.empty)
    else
      pool
        .use(session => session.execute(Statements.allDefinitions(ids.size))(ids))
        .map(_.groupMap(_._1)(_._2))

  private object Statements {
    private val rowDecoder: skunk.Decoder[(SymbolId, DefinitionLocationRow)] =
      (Codecs.symbolId *: Codecs.documentId *: int4 *: int4 *: int4 *: int4).map {
        case (symbolId, document, sl, sc, el, ec) =>
          symbolId -> DefinitionLocationRow(document, sl, sc, el, ec)
      }

    def allDefinitions(size: Int): skunk.Query[List[SymbolId], (SymbolId, DefinitionLocationRow)] =
      sql"""SELECT symbol_id, document_id, sl, sc, el, ec
              FROM (
                SELECT d.symbol_id, d.document_id, d.sl, d.sc, d.el, d.ec,
                       row_number() OVER (
                         PARTITION BY d.symbol_id ORDER BY d.snapshot_id, d.document_id, d.sl, d.sc
                       ) AS rn
                  FROM definition d
                  JOIN snapshot s ON s.id = d.snapshot_id
                  JOIN repo r ON r.id = s.repo_id
                 WHERE d.symbol_id IN (${Codecs.symbolId.list(size)})
                   AND s.status = 'ready' AND r.visibility <> 'private'
              ) ranked
             WHERE rn <= 200
             ORDER BY symbol_id, document_id, sl, sc"""
        .query(rowDecoder)
  }
}
