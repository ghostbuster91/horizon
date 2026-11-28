package horizon.api.datasources

import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.{Bridge, Pagination, SymbolReferencesArgs}
import horizon.db.{Codecs, DocumentId}
import horizon.scip.{Digest128, RepoId}

/** One tier-1 posting row behind `Symbol.references` — everything `ReferencesResolver`
  * needs to build a `FileReferenceGroup`/`Location` without a second round trip.
  */
final case class ReferencePostingRow(
    repoId: RepoId,
    org: String,
    name: String,
    documentId: DocumentId,
    path: String,
    blobUri: Option[String],
    refCount: Int,
    commitSha: String,
    ref: String
)

final case class SymbolReferencesPage(
    totalCount: Int,
    page: List[ReferencePostingRow],
    hasMore: Boolean
)

final case class SymbolReferencesRequest(symbolKey: Digest128, args: SymbolReferencesArgs)
    extends Request[Throwable, SymbolReferencesPage]

/** `Symbol.references` (spec §6): batched by `symbol_key` the same way [[SymbolMetaDataSource]]
  * batches by `symbol_hash` — a view resolving `.references` on many `Symbol`s (e.g. every
  * occurrence in one document) should produce one `IN (...)` query per distinct page of
  * arguments, not one `symbol_key = X` query per symbol.
  *
  * Grouped by `args` first (same reason [[DefinitionDataSource]] groups by `fromSnapshot`):
  * two requests only batch into the same SQL round if they ask for the same page, since the
  * cursor and page size are plain `WHERE`/`LIMIT` values, not something an `IN (...)` query
  * can vary per key.
  */
object SymbolReferencesDataSource {

  def live(
      pool: Resource[IO, Session[IO]]
  )(using IORuntime): DataSource[Any, SymbolReferencesRequest] =
    DataSource.fromFunctionBatchedZIO("SymbolReferences") {
      (requests: Chunk[SymbolReferencesRequest]) =>
        Bridge.task(resolveAll(pool, requests.toList)).map { byRequest =>
          requests.map(request =>
            byRequest.getOrElse(request, SymbolReferencesPage(0, Nil, hasMore = false))
          )
        }
    }

  private def resolveAll(
      pool: Resource[IO, Session[IO]],
      requests: List[SymbolReferencesRequest]
  ): IO[Map[SymbolReferencesRequest, SymbolReferencesPage]] =
    pool.use { session =>
      requests
        .groupBy(_.args)
        .toList
        .traverse { case (args, group) =>
          resolveGroup(session, args, group.map(_.symbolKey).distinct)
        }
        .map(_.flatten.toMap)
    }

  private def resolveGroup(
      session: Session[IO],
      args: SymbolReferencesArgs,
      keys: List[Digest128]
  ): IO[List[(SymbolReferencesRequest, SymbolReferencesPage)]] = {
    val pageSize = Pagination.pageSize(args.first)
    val after    = args.after.flatMap(Pagination.decodeCursor).getOrElse(-1L)
    for {
      totals <- fetchTotals(session, keys)
      rows   <- fetchPage(session, keys, after, pageSize + 1)
      byKey   = rows.groupMap(_._1)(_._2)
    } yield keys.map { key =>
      val (page, hasMore) = Pagination.splitOverfetch(byKey.getOrElse(key, Nil), pageSize)
      SymbolReferencesRequest(key, args) -> SymbolReferencesPage(
        totals.getOrElse(key, 0),
        page,
        hasMore
      )
    }
  }

  private def fetchTotals(
      session: Session[IO],
      keys: List[Digest128]
  ): IO[Map[Digest128, Int]] =
    if keys.isEmpty then IO.pure(Map.empty)
    else session.execute(Statements.totals(keys.size))(keys).map(_.toMap)

  private def fetchPage(
      session: Session[IO],
      keys: List[Digest128],
      after: Long,
      limit: Int
  ): IO[List[(Digest128, ReferencePostingRow)]] =
    if keys.isEmpty then IO.pure(Nil)
    else session.execute(Statements.page(keys.size))((keys, after, limit))

  private object Statements {
    def totals(size: Int): skunk.Query[List[Digest128], (Digest128, Int)] =
      sql"""SELECT sd.symbol_key, COALESCE(SUM(sd.ref_count), 0)::int
              FROM symbol_document sd
              JOIN repo r ON r.id = sd.repo_id
             WHERE sd.symbol_key IN (${Codecs.digest128.list(size)}) AND r.visibility <> 'private'
             GROUP BY sd.symbol_key"""
        .query(Codecs.digest128 *: int4)

    private val pageDecoder: skunk.Decoder[(Digest128, ReferencePostingRow)] =
      (Codecs.digest128 *: Codecs.repoId *: text *: text *: Codecs.documentId *: text *: text.opt *:
        int4 *: text *: text).map {
        case (key, repoId, org, name, documentId, path, blobUri, refCount, commitSha, ref) =>
          key -> ReferencePostingRow(
            repoId,
            org,
            name,
            documentId,
            path,
            blobUri,
            refCount,
            commitSha,
            ref
          )
      }

    // Windowed per `symbol_key` rather than a flat `LIMIT`: batching turns one
    // `symbol_key = X LIMIT n` into one `symbol_key IN (...)`, and only a window
    // function keeps the per-key overfetch-by-one page size intact across the batch.
    //
    // `ref_count > 0` drops the postings whose only occurrence is the definition (§3):
    // those are not reference groups, and listing them would render an empty group, cost
    // a blob fetch that yields no `nodes`, and disagree with `totalCount` — which sums
    // the very same `ref_count`s.
    def page(
        size: Int
    ): skunk.Query[(List[Digest128], Long, Int), (Digest128, ReferencePostingRow)] =
      sql"""SELECT symbol_key, repo_id, org, name, document_id, path, blob_uri, ref_count,
                   commit_sha, ref
              FROM (
                SELECT sd.symbol_key AS symbol_key, r.id AS repo_id, r.ghe_org AS org,
                       r.ghe_name AS name, doc.id AS document_id, doc.relative_path AS path,
                       doc.occurrence_blob_uri AS blob_uri, sd.ref_count AS ref_count,
                       s.commit_sha AS commit_sha, s.ref AS ref,
                       row_number() OVER (PARTITION BY sd.symbol_key ORDER BY doc.id) AS rn
                  FROM symbol_document sd
                  JOIN document doc ON doc.id = sd.document_id
                  JOIN snapshot s ON s.id = doc.snapshot_id
                  JOIN repo r ON r.id = sd.repo_id
                 WHERE sd.symbol_key IN (${Codecs.digest128.list(size)})
                   AND r.visibility <> 'private'
                   AND sd.ref_count > 0
                   AND doc.id > $int8
              ) ranked
             WHERE rn <= $int4
             ORDER BY symbol_key, document_id"""
        .query(pageDecoder)
  }
}
