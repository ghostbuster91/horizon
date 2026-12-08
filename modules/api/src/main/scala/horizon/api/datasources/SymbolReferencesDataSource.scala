package horizon.api.datasources

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.{Bridge, Pagination, RepoAccess}
import horizon.db.{Codecs, DocumentId, SnapshotId}
import horizon.scip.{Digest128, RepoId}

/** Scope constraint applied to `Symbol.references` / `Document.references` (spec §6), and
  * with it which snapshots are read (ADR 0027).
  *
  * Across repositories ([[Global]], [[Organization]]) a repository is one snapshot, the
  * head of its default branch: every other `ready` snapshot of it, a branch's or a pull
  * request's, holds mostly the same call sites again. Inside one checkout ([[Snapshot]],
  * [[Document]]) the answer comes from the snapshot the question was asked in, whatever
  * ref that is.
  */
enum ReferenceScopeFilter {
  case Global
  case Organization(org: String)

  /** GraphQL's `REPOSITORY`: the repository as the snapshot being browsed has it. */
  case Snapshot(snapshotId: SnapshotId)
  case Document(documentId: DocumentId)
}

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
    ref: String,
    /** Whether git tracks the file at the commit (ADR 0046); `None` when not known. */
    tracked: Option[Boolean]
)

final case class SymbolReferencesPage(
    totalCount: Int,
    page: List[ReferencePostingRow],
    hasMore: Boolean
)

/** A repository to leave out of every count and page, as lowercase `owner/name` — the form
  * the statements compare against (an owner or name never contains `/`). `None` excludes
  * nothing: `IS DISTINCT FROM NULL` holds for every row.
  */
type ExcludedRepository = Option[String]

object ExcludedRepository {
  def of(owner: String, name: String): ExcludedRepository = Some(s"$owner/$name".toLowerCase)
}

final case class SymbolReferencesRequest(
    symbolKey: Digest128,
    first: Option[Int],
    after: Option[String],
    scope: ReferenceScopeFilter,
    access: RepoAccess,
    excluded: ExcludedRepository = None
) extends Request[Throwable, SymbolReferencesPage]

/** `Symbol.references` (spec §6): batched by `symbol_key` the same way [[SymbolMetaDataSource]]
  * batches by `symbol_hash` — a view resolving `.references` on many `Symbol`s (e.g. every
  * occurrence in one document) should produce one `IN (...)` query per distinct page of
  * arguments and scope, not one `symbol_key = X` query per symbol.
  */
object SymbolReferencesDataSource {

  def live(
      pool: Resource[IO, Session[IO]]
  )(using Bridge.Runner): DataSource[Any, SymbolReferencesRequest] =
    DataSource.fromFunctionBatchedZIO("SymbolReferences") {
      (requests: Chunk[SymbolReferencesRequest]) =>
        Bridge.task(resolveAll(pool, requests.toList)).map { byRequest =>
          requests.map(request =>
            byRequest.getOrElse(request, SymbolReferencesPage(0, Nil, hasMore = false))
          )
        }
    }

  private final case class GroupKey(
      first: Option[Int],
      after: Option[String],
      scope: ReferenceScopeFilter,
      access: RepoAccess,
      excluded: ExcludedRepository
  )

  private def resolveAll(
      pool: Resource[IO, Session[IO]],
      requests: List[SymbolReferencesRequest]
  ): IO[Map[SymbolReferencesRequest, SymbolReferencesPage]] =
    pool.use { session =>
      requests
        .groupBy(req => GroupKey(req.first, req.after, req.scope, req.access, req.excluded))
        .toList
        .traverse { case (groupKey, group) =>
          resolveGroup(session, groupKey, group.map(_.symbolKey).distinct)
        }
        .map(_.flatten.toMap)
    }

  private def resolveGroup(
      session: Session[IO],
      groupKey: GroupKey,
      keys: List[Digest128]
  ): IO[List[(SymbolReferencesRequest, SymbolReferencesPage)]] = {
    val pageSize = Pagination.pageSize(groupKey.first)
    val after    = groupKey.after.flatMap(Pagination.decodeCursor).getOrElse(-1L)
    for {
      totals <- fetchTotals(session, keys, groupKey.scope, groupKey.access, groupKey.excluded)
      rows   <- fetchPage(
                session,
                keys,
                after,
                pageSize + 1,
                groupKey.scope,
                groupKey.access,
                groupKey.excluded
              )
      byKey = rows.groupMap(_._1)(_._2)
    } yield keys.map { key =>
      val (page, hasMore) = Pagination.splitOverfetch(byKey.getOrElse(key, Nil), pageSize)
      SymbolReferencesRequest(
        key,
        groupKey.first,
        groupKey.after,
        groupKey.scope,
        groupKey.access,
        groupKey.excluded
      ) ->
        SymbolReferencesPage(
          totals.getOrElse(key, 0),
          page,
          hasMore
        )
    }
  }

  private def fetchTotals(
      session: Session[IO],
      keys: List[Digest128],
      scope: ReferenceScopeFilter,
      access: RepoAccess,
      excluded: ExcludedRepository
  ): IO[Map[Digest128, Int]] =
    if keys.isEmpty then IO.pure(Map.empty)
    else {
      val query = scope match {
        case ReferenceScopeFilter.Global =>
          session.execute(Statements.totalsGlobal(keys.size))((keys, access, excluded))
        case ReferenceScopeFilter.Organization(org) =>
          session.execute(Statements.totalsOrg(keys.size))((keys, access, excluded, org))
        case ReferenceScopeFilter.Snapshot(snapshotId) =>
          session.execute(Statements.totalsSnapshot(keys.size))(
            (keys, access, excluded, snapshotId)
          )
        case ReferenceScopeFilter.Document(documentId) =>
          session.execute(Statements.totalsDocument(keys.size))(
            (keys, access, excluded, documentId)
          )
      }
      query.map(_.toMap)
    }

  private def fetchPage(
      session: Session[IO],
      keys: List[Digest128],
      after: Long,
      limit: Int,
      scope: ReferenceScopeFilter,
      access: RepoAccess,
      excluded: ExcludedRepository
  ): IO[List[(Digest128, ReferencePostingRow)]] =
    if keys.isEmpty then IO.pure(Nil)
    else
      scope match {
        case ReferenceScopeFilter.Global =>
          session.execute(Statements.pageGlobal(keys.size))((keys, access, excluded, after, limit))
        case ReferenceScopeFilter.Organization(org) =>
          session.execute(Statements.pageOrg(keys.size))(
            (keys, access, excluded, org, after, limit)
          )
        case ReferenceScopeFilter.Snapshot(snapshotId) =>
          session.execute(Statements.pageSnapshot(keys.size))(
            (keys, access, excluded, snapshotId, after, limit)
          )
        case ReferenceScopeFilter.Document(documentId) =>
          session.execute(Statements.pageDocument(keys.size))(
            (keys, access, excluded, documentId, after, limit)
          )
      }

  private object Statements {
    // Every totals & page query joins `snapshot s` with `s.status = 'ready'` (spec §2, §4):
    // partial (`ingesting`), `failed`, and retained `superseded` snapshots must never inflate
    // reference counts or surface in postings.

    /** The one snapshot that stands for a repository when references are added up across
      * repositories (ADR 0027): the `ready` head of its default branch, per tool. Spelled
      * as `DefinitionDataSource` spells the default branch, `refs/heads/` included.
      *
      * A Maven artifact has no branch (ADR 0037), and its releases keep their postings
      * (ADR 0038), so it is counted by one of those: the release indexed last. One, for the
      * reason a repository is counted by one branch: every version of a library repeats
      * most of the calls it makes to itself.
      */
    private val DefaultBranchHead: String =
      """(
           (s.kind = 'branch_head' AND s.ref = 'refs/heads/' || r.default_branch)
           OR (
             r.ghe_org LIKE 'maven:%'
             AND s.id = (
               SELECT latest.id
                 FROM snapshot latest
                WHERE latest.repo_id = r.id AND latest.status = 'ready'
                  AND latest.kind = 'release'
                ORDER BY latest.indexed_at DESC NULLS LAST, latest.id DESC
                LIMIT 1
             )
           )
         )"""

    def totalsGlobal(
        size: Int
    ): skunk.Query[(List[Digest128], RepoAccess, ExcludedRepository), (Digest128, Int)] =
      sql"""SELECT sd.symbol_key, COALESCE(SUM(sd.ref_count), 0)::int
              FROM symbol_document sd
              JOIN snapshot s ON s.id = sd.snapshot_id
              JOIN repo r ON r.id = sd.repo_id
             WHERE sd.symbol_key IN (${Codecs.digest128.list(size)})
               AND s.status = 'ready'
               AND #$DefaultBranchHead
               AND ${RepoAccess.visible("r")}
               AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
             GROUP BY sd.symbol_key"""
        .query(Codecs.digest128 *: int4)

    def totalsOrg(
        size: Int
    ): skunk.Query[(List[Digest128], RepoAccess, ExcludedRepository, String), (Digest128, Int)] =
      sql"""SELECT sd.symbol_key, COALESCE(SUM(sd.ref_count), 0)::int
              FROM symbol_document sd
              JOIN snapshot s ON s.id = sd.snapshot_id
              JOIN repo r ON r.id = sd.repo_id
             WHERE sd.symbol_key IN (${Codecs.digest128.list(size)})
               AND s.status = 'ready'
               AND #$DefaultBranchHead
               AND ${RepoAccess.visible("r")}
               AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
               AND lower(r.ghe_org) = lower($text)
             GROUP BY sd.symbol_key"""
        .query(Codecs.digest128 *: int4)

    def totalsSnapshot(
        size: Int
    ): skunk.Query[
      (List[Digest128], RepoAccess, ExcludedRepository, SnapshotId),
      (Digest128, Int)
    ] =
      sql"""SELECT sd.symbol_key, COALESCE(SUM(sd.ref_count), 0)::int
              FROM symbol_document sd
              JOIN snapshot s ON s.id = sd.snapshot_id
              JOIN repo r ON r.id = sd.repo_id
             WHERE sd.symbol_key IN (${Codecs.digest128.list(size)})
               AND s.status = 'ready'
               AND ${RepoAccess.visible("r")}
               AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
               AND sd.snapshot_id = ${Codecs.snapshotId}
             GROUP BY sd.symbol_key"""
        .query(Codecs.digest128 *: int4)

    def totalsDocument(
        size: Int
    ): skunk.Query[
      (List[Digest128], RepoAccess, ExcludedRepository, DocumentId),
      (Digest128, Int)
    ] =
      sql"""SELECT sd.symbol_key, COALESCE(SUM(sd.ref_count), 0)::int
              FROM symbol_document sd
              JOIN snapshot s ON s.id = sd.snapshot_id
              JOIN repo r ON r.id = sd.repo_id
             WHERE sd.symbol_key IN (${Codecs.digest128.list(size)})
               AND s.status = 'ready'
               AND ${RepoAccess.visible("r")}
               AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
               AND sd.document_id = ${Codecs.documentId}
             GROUP BY sd.symbol_key"""
        .query(Codecs.digest128 *: int4)

    private val pageDecoder: skunk.Decoder[(Digest128, ReferencePostingRow)] =
      (Codecs.digest128 *: Codecs.repoId *: text *: text *: Codecs.documentId *: text *: text.opt *:
        int4 *: text *: text *: bool.opt).map {
        case (
              key,
              repoId,
              org,
              name,
              documentId,
              path,
              blobUri,
              refCount,
              commitSha,
              ref,
              tracked
            ) =>
          key -> ReferencePostingRow(
            repoId,
            org,
            name,
            documentId,
            path,
            blobUri,
            refCount,
            commitSha,
            ref,
            tracked
          )
      }

    def pageGlobal(
        size: Int
    ): skunk.Query[
      (List[Digest128], RepoAccess, ExcludedRepository, Long, Int),
      (Digest128, ReferencePostingRow)
    ] =
      sql"""SELECT symbol_key, repo_id, org, name, document_id, path, blob_uri, ref_count,
                   commit_sha, ref, tracked
              FROM (
                SELECT sd.symbol_key AS symbol_key, r.id AS repo_id, r.ghe_org AS org,
                       r.ghe_name AS name, doc.id AS document_id, doc.relative_path AS path,
                       doc.occurrence_blob_uri AS blob_uri, sd.ref_count AS ref_count,
                       s.commit_sha AS commit_sha, s.ref AS ref, doc.tracked AS tracked,
                       row_number() OVER (PARTITION BY sd.symbol_key ORDER BY doc.id) AS rn
                  FROM symbol_document sd
                  JOIN document doc ON doc.id = sd.document_id
                  JOIN snapshot s ON s.id = sd.snapshot_id
                  JOIN repo r ON r.id = sd.repo_id
                 WHERE sd.symbol_key IN (${Codecs.digest128.list(size)})
                   AND s.status = 'ready'
                   AND #$DefaultBranchHead
                   AND ${RepoAccess.visible("r")}
                   AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
                   AND sd.ref_count > 0
                   AND doc.id > $int8
              ) ranked
             WHERE rn <= $int4
             ORDER BY symbol_key, document_id"""
        .query(pageDecoder)

    def pageOrg(
        size: Int
    ): skunk.Query[
      (List[Digest128], RepoAccess, ExcludedRepository, String, Long, Int),
      (Digest128, ReferencePostingRow)
    ] =
      sql"""SELECT symbol_key, repo_id, org, name, document_id, path, blob_uri, ref_count,
                   commit_sha, ref, tracked
              FROM (
                SELECT sd.symbol_key AS symbol_key, r.id AS repo_id, r.ghe_org AS org,
                       r.ghe_name AS name, doc.id AS document_id, doc.relative_path AS path,
                       doc.occurrence_blob_uri AS blob_uri, sd.ref_count AS ref_count,
                       s.commit_sha AS commit_sha, s.ref AS ref, doc.tracked AS tracked,
                       row_number() OVER (PARTITION BY sd.symbol_key ORDER BY doc.id) AS rn
                  FROM symbol_document sd
                  JOIN document doc ON doc.id = sd.document_id
                  JOIN snapshot s ON s.id = sd.snapshot_id
                  JOIN repo r ON r.id = sd.repo_id
                 WHERE sd.symbol_key IN (${Codecs.digest128.list(size)})
                   AND s.status = 'ready'
                   AND #$DefaultBranchHead
                   AND ${RepoAccess.visible("r")}
                   AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
                   AND lower(r.ghe_org) = lower($text)
                   AND sd.ref_count > 0
                   AND doc.id > $int8
              ) ranked
             WHERE rn <= $int4
             ORDER BY symbol_key, document_id"""
        .query(pageDecoder)

    def pageSnapshot(
        size: Int
    ): skunk.Query[
      (List[Digest128], RepoAccess, ExcludedRepository, SnapshotId, Long, Int),
      (Digest128, ReferencePostingRow)
    ] =
      sql"""SELECT symbol_key, repo_id, org, name, document_id, path, blob_uri, ref_count,
                   commit_sha, ref, tracked
              FROM (
                SELECT sd.symbol_key AS symbol_key, r.id AS repo_id, r.ghe_org AS org,
                       r.ghe_name AS name, doc.id AS document_id, doc.relative_path AS path,
                       doc.occurrence_blob_uri AS blob_uri, sd.ref_count AS ref_count,
                       s.commit_sha AS commit_sha, s.ref AS ref, doc.tracked AS tracked,
                       row_number() OVER (PARTITION BY sd.symbol_key ORDER BY doc.id) AS rn
                  FROM symbol_document sd
                  JOIN document doc ON doc.id = sd.document_id
                  JOIN snapshot s ON s.id = sd.snapshot_id
                  JOIN repo r ON r.id = sd.repo_id
                 WHERE sd.symbol_key IN (${Codecs.digest128.list(size)})
                   AND s.status = 'ready'
                   AND ${RepoAccess.visible("r")}
                   AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
                   AND sd.snapshot_id = ${Codecs.snapshotId}
                   AND sd.ref_count > 0
                   AND doc.id > $int8
              ) ranked
             WHERE rn <= $int4
             ORDER BY symbol_key, document_id"""
        .query(pageDecoder)

    def pageDocument(
        size: Int
    ): skunk.Query[
      (List[Digest128], RepoAccess, ExcludedRepository, DocumentId, Long, Int),
      (Digest128, ReferencePostingRow)
    ] =
      sql"""SELECT symbol_key, repo_id, org, name, document_id, path, blob_uri, ref_count,
                   commit_sha, ref, tracked
              FROM (
                SELECT sd.symbol_key AS symbol_key, r.id AS repo_id, r.ghe_org AS org,
                       r.ghe_name AS name, doc.id AS document_id, doc.relative_path AS path,
                       doc.occurrence_blob_uri AS blob_uri, sd.ref_count AS ref_count,
                       s.commit_sha AS commit_sha, s.ref AS ref, doc.tracked AS tracked,
                       row_number() OVER (PARTITION BY sd.symbol_key ORDER BY doc.id) AS rn
                  FROM symbol_document sd
                  JOIN document doc ON doc.id = sd.document_id
                  JOIN snapshot s ON s.id = sd.snapshot_id
                  JOIN repo r ON r.id = sd.repo_id
                 WHERE sd.symbol_key IN (${Codecs.digest128.list(size)})
                   AND s.status = 'ready'
                   AND ${RepoAccess.visible("r")}
                   AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
                   AND sd.document_id = ${Codecs.documentId}
                   AND sd.ref_count > 0
                   AND doc.id > $int8
              ) ranked
             WHERE rn <= $int4
             ORDER BY symbol_key, document_id"""
        .query(pageDecoder)
  }
}
