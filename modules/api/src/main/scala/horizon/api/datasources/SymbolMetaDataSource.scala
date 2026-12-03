package horizon.api.datasources

import cats.effect.std.Dispatcher
import cats.effect.{IO, Resource}
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.Bridge
import horizon.db.{Codecs, SymbolId}
import horizon.scip.Digest128

/** What `symbol` carries for every row, keyed by its `symbol_hash` — the digest a global
  * occurrence's raw text hashes to (spec §2). This is the batched answer to the exact N+1
  * spec §6 calls out by name: "a single file view walks `[Occurrence] → Symbol →
  * definition]`, which fans out to thousands of lookups." A document's occurrences each
  * carry a raw symbol string; turning *all* of them into `Symbol` metadata is one query
  * here instead of one per occurrence, however many thousands that is.
  */
final case class SymbolMetaRow(
    id: SymbolId,
    text: String,
    displayName: Option[String],
    kindNum: Option[Int],
    pkgName: String,
    pkgVersion: String,
    symbolKey: Digest128,
    isSentinelPackage: Boolean
)

final case class SymbolMetaRequest(hash: Digest128)
    extends Request[Throwable, Option[SymbolMetaRow]]

object SymbolMetaDataSource {

  def live(
      pool: Resource[IO, Session[IO]]
  )(using Dispatcher[IO]): DataSource[Any, SymbolMetaRequest] =
    DataSource.fromFunctionBatchedZIO("SymbolMeta") { (requests: Chunk[SymbolMetaRequest]) =>
      val hashes = requests.map(_.hash).toList.distinct
      Bridge
        .task(fetch(pool, hashes))
        .map(byHash => requests.map(request => byHash.get(request.hash)))
    }

  private def fetch(
      pool: Resource[IO, Session[IO]],
      hashes: List[Digest128]
  ): IO[Map[Digest128, SymbolMetaRow]] =
    if hashes.isEmpty then IO.pure(Map.empty)
    else
      pool
        .use(session => session.execute(Statements.byHash(hashes.size))(hashes))
        .map(_.map(row => row.hash -> row.meta).toMap)

  private final case class Row(hash: Digest128, meta: SymbolMetaRow)

  private object Statements {
    private val rowDecoder: skunk.Decoder[Row] =
      (Codecs.digest128 *: Codecs.symbolId *: text *: text.opt *: int4.opt *: text *: text *:
        Codecs.digest128 *: bool).map {
        case (hash, id, text, displayName, kindNum, pkgName, pkgVersion, symbolKey, sentinel) =>
          Row(
            hash,
            SymbolMetaRow(id, text, displayName, kindNum, pkgName, pkgVersion, symbolKey, sentinel)
          )
      }

    /** Parameterized by `size`, following `SnapshotWriter`'s convention for a
      * variable-length `IN (...)`: the batch width a document view produces is not known
      * ahead of time.
      */
    def byHash(size: Int): skunk.Query[List[Digest128], Row] =
      sql"""SELECT symbol_hash, id, symbol_text, display_name, kind_num, pkg_name, pkg_version,
                   symbol_key, is_sentinel_package
              FROM symbol
             WHERE symbol_hash IN (${Codecs.digest128.list(size)})"""
        .query(rowDecoder)
  }
}
