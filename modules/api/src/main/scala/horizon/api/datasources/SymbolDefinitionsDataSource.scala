package horizon.api.datasources

import cats.effect.std.Dispatcher
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.{Bridge, RepoAccess}
import horizon.db.{Codecs, DocumentId}
import horizon.scip.Digest128

/** `Symbol.definitions` (spec §2, §6): every visible definition providing this symbol
  * across all repositories and versions — keyed by `symbol_key` so an approximate step-4
  * resolution never hides what other versions or repos were available (while sentinel
  * symbols remain strictly repo-isolated because their `symbol_key` is repo-scoped).
  */
final case class DefinitionLocationRow(documentId: DocumentId, sl: Int, sc: Int, el: Int, ec: Int)

final case class SymbolDefinitionsRequest(symbolKey: Digest128, access: RepoAccess)
    extends Request[Throwable, List[DefinitionLocationRow]]

object SymbolDefinitionsDataSource {

  def live(
      pool: Resource[IO, Session[IO]]
  )(using Dispatcher[IO]): DataSource[Any, SymbolDefinitionsRequest] =
    DataSource.fromFunctionBatchedZIO("SymbolDefinitions") {
      (requests: Chunk[SymbolDefinitionsRequest]) =>
        Bridge
          .task(
            requests.toList
              .groupBy(_.access)
              .toList
              .traverse { case (access, group) =>
                fetch(pool, access, group.map(_.symbolKey).distinct).map(byKey =>
                  group.map(request => request -> byKey.getOrElse(request.symbolKey, Nil))
                )
              }
              .map(_.flatten.toMap)
          )
          .map(byRequest => requests.map(request => byRequest.getOrElse(request, Nil)))
    }

  private def fetch(
      pool: Resource[IO, Session[IO]],
      access: RepoAccess,
      keys: List[Digest128]
  ): IO[Map[Digest128, List[DefinitionLocationRow]]] =
    if keys.isEmpty then IO.pure(Map.empty)
    else
      pool
        .use(session => session.execute(Statements.allDefinitions(keys.size))((keys, access)))
        .map(_.groupMap(_._1)(_._2))

  private object Statements {
    private val rowDecoder: skunk.Decoder[(Digest128, DefinitionLocationRow)] =
      (Codecs.digest128 *: Codecs.documentId *: int4 *: int4 *: int4 *: int4).map {
        case (symbolKey, document, sl, sc, el, ec) =>
          symbolKey -> DefinitionLocationRow(document, sl, sc, el, ec)
      }

    def allDefinitions(
        size: Int
    ): skunk.Query[(List[Digest128], RepoAccess), (Digest128, DefinitionLocationRow)] =
      sql"""SELECT symbol_key, document_id, sl, sc, el, ec
              FROM (
                SELECT sym.symbol_key, d.document_id, d.sl, d.sc, d.el, d.ec,
                       row_number() OVER (
                         PARTITION BY sym.symbol_key
                         ORDER BY (s.kind = 'release'), s.indexed_at DESC NULLS LAST,
                                  d.snapshot_id, d.document_id, d.sl, d.sc
                       ) AS rn
                  FROM symbol sym
                  JOIN definition d ON d.symbol_id = sym.id
                  JOIN snapshot s ON s.id = d.snapshot_id
                  JOIN repo r ON r.id = s.repo_id
                 WHERE sym.symbol_key IN (${Codecs.digest128.list(size)})
                   AND s.status = 'ready' AND ${RepoAccess.visible("r")}
              ) ranked
             WHERE rn <= 200
             ORDER BY symbol_key, rn"""
        .query(rowDecoder)
  }
}
