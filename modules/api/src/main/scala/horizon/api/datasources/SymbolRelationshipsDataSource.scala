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
import horizon.db.{Codecs, SnapshotId, SymbolId}
import horizon.scip.Digest128

/** `Symbol.relationships` (spec §6): outgoing edges from one symbol, scoped to
  * `snapshotId` when reached from a specific snapshot so hierarchies from different
  * library versions never blend together (matching `symbol_relationship`'s snapshot key),
  * or aggregated across ready visible snapshots for a bare top-level `symbol(text)` query.
  */
final case class RelationshipRow(hash: Digest128, text: String, flags: Int)

final case class SymbolRelationshipsRequest(
    symbolId: SymbolId,
    snapshotId: Option[SnapshotId],
    access: RepoAccess
) extends Request[Throwable, List[RelationshipRow]]

object SymbolRelationshipsDataSource {

  def live(
      pool: Resource[IO, Session[IO]]
  )(using Dispatcher[IO]): DataSource[Any, SymbolRelationshipsRequest] =
    DataSource.fromFunctionBatchedZIO("SymbolRelationships") {
      (requests: Chunk[SymbolRelationshipsRequest]) =>
        Bridge.task(fetchAll(pool, requests.toList)).map { byRequest =>
          requests.map(request => byRequest.getOrElse(request, Nil))
        }
    }

  private def fetchAll(
      pool: Resource[IO, Session[IO]],
      requests: List[SymbolRelationshipsRequest]
  ): IO[Map[SymbolRelationshipsRequest, List[RelationshipRow]]] =
    pool.use { session =>
      requests
        .groupBy(request => (request.snapshotId, request.access))
        .toList
        .traverse { case ((snapshotId, access), group) =>
          val ids = group.map(_.symbolId).distinct
          fetchGroup(session, snapshotId, access, ids).map { byId =>
            ids.map(id =>
              SymbolRelationshipsRequest(id, snapshotId, access) -> byId.getOrElse(id, Nil)
            )
          }
        }
        .map(_.flatten.toMap)
    }

  private def fetchGroup(
      session: Session[IO],
      snapshotId: Option[SnapshotId],
      access: RepoAccess,
      ids: List[SymbolId]
  ): IO[Map[SymbolId, List[RelationshipRow]]] =
    if ids.isEmpty then IO.pure(Map.empty)
    else
      snapshotId match {
        case Some(snapshot) =>
          session
            .execute(Statements.relationshipsInSnapshot(ids.size))((snapshot, ids, access))
            .map(_.groupMap(_._1)(_._2))
        case None =>
          session
            .execute(Statements.relationshipsGlobal(ids.size))((ids, access))
            .map(_.groupMap(_._1)(_._2))
      }

  private object Statements {
    private val rowDecoder: skunk.Decoder[(SymbolId, RelationshipRow)] =
      (Codecs.symbolId *: Codecs.digest128 *: text *: int4).map {
        case (fromSymbolId, hash, symbolText, flags) =>
          fromSymbolId -> RelationshipRow(hash, symbolText, flags)
      }

    def relationshipsInSnapshot(
        size: Int
    ): skunk.Query[(SnapshotId, List[SymbolId], RepoAccess), (SymbolId, RelationshipRow)] =
      sql"""SELECT from_symbol_id, symbol_hash, symbol_text, flags
              FROM (
                SELECT sr.from_symbol_id, sym.symbol_hash, sym.symbol_text, sr.flags::int AS flags,
                       row_number() OVER (
                         PARTITION BY sr.from_symbol_id ORDER BY sym.symbol_hash
                       ) AS rn
                  FROM symbol_relationship sr
                  JOIN symbol sym ON sym.id = sr.to_symbol_id
                  JOIN snapshot s ON s.id = sr.snapshot_id
                  JOIN repo r ON r.id = s.repo_id
                 WHERE sr.snapshot_id = ${Codecs.snapshotId}
                   AND sr.from_symbol_id IN (${Codecs.symbolId.list(size)})
                   AND s.status = 'ready' AND ${RepoAccess.visible("r")}
              ) ranked
             WHERE rn <= 200
             ORDER BY from_symbol_id, symbol_hash"""
        .query(rowDecoder)

    def relationshipsGlobal(
        size: Int
    ): skunk.Query[(List[SymbolId], RepoAccess), (SymbolId, RelationshipRow)] =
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
                       AND s.status = 'ready' AND ${RepoAccess.visible("r")}
                     GROUP BY sr.from_symbol_id, sym.id, sym.symbol_hash, sym.symbol_text
                  ) grouped
              ) ranked
             WHERE rn <= 200
             ORDER BY from_symbol_id, symbol_hash"""
        .query(rowDecoder)
  }
}
