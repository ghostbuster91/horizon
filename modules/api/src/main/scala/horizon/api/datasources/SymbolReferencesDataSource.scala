package horizon.api.datasources

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.Session
import skunk.codec.all.*
import skunk.data.Arr
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.{Bridge, Pagination, RepoAccess}
import horizon.db.{Codecs, DocumentId, SnapshotId}
import horizon.resolution.SymbolNames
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
    hasMore: Boolean,
    /** Every key the postings were read under: the symbol's own, and the same descriptors
      * under each name of its package (ADR 0051). An occurrence is one of these references
      * when its symbol's key is among them.
      */
    names: Set[Digest128] = Set.empty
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
  * occurrence in one document) should produce one query per distinct page of arguments
  * and scope, not one `symbol_key = X` query per symbol.
  *
  * A symbol's references are those of every name of its package (ADR 0051 decision 6),
  * which `horizon.resolution.SymbolNames` computes before the postings are read. Scopes,
  * the default-branch rule and the ACL predicate apply to each key as they do to one.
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

  /** Each requested key with every key it is counted under (ADR 0051 decision 6), as two
    * parallel arrays of hex: the statements join postings on the second and group by the
    * first. A key with no alias is paired with itself alone.
    */
  private type Names = (Arr[String], Arr[String])

  private def namesOf(expanded: Map[Digest128, Set[Digest128]]): Names = {
    val pairs = expanded.toList.flatMap((root, members) => members.toList.map(root -> _))
    (SymbolNames.hex(pairs.map(_._1)), SymbolNames.hex(pairs.map(_._2)))
  }

  private def resolveGroup(
      session: Session[IO],
      groupKey: GroupKey,
      keys: List[Digest128]
  ): IO[List[(SymbolReferencesRequest, SymbolReferencesPage)]] = {
    val pageSize = Pagination.pageSize(groupKey.first)
    val after    = groupKey.after.flatMap(Pagination.decodeCursor).getOrElse(-1L)
    if keys.isEmpty then IO.pure(Nil)
    else
      for {
        expanded <- SymbolNames.sql(session).expand(keys)
        names     = namesOf(expanded)
        totals   <- fetchTotals(session, names, groupKey.scope, groupKey.access, groupKey.excluded)
        rows     <- fetchPage(
                  session,
                  names,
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
            hasMore,
            expanded.getOrElse(key, Set(key))
          )
      }
  }

  private def fetchTotals(
      session: Session[IO],
      names: Names,
      scope: ReferenceScopeFilter,
      access: RepoAccess,
      excluded: ExcludedRepository
  ): IO[Map[Digest128, Int]] =
    (scope match {
      case ReferenceScopeFilter.Global =>
        session.execute(Statements.totalsGlobal)((names, access, excluded))
      case ReferenceScopeFilter.Organization(org) =>
        session.execute(Statements.totalsOrg)((names, access, excluded, org))
      case ReferenceScopeFilter.Snapshot(snapshotId) =>
        session.execute(Statements.totalsSnapshot)((names, access, excluded, snapshotId))
      case ReferenceScopeFilter.Document(documentId) =>
        session.execute(Statements.totalsDocument)((names, access, excluded, documentId))
    }).map(_.toMap)

  private def fetchPage(
      session: Session[IO],
      names: Names,
      after: Long,
      limit: Int,
      scope: ReferenceScopeFilter,
      access: RepoAccess,
      excluded: ExcludedRepository
  ): IO[List[(Digest128, ReferencePostingRow)]] =
    scope match {
      case ReferenceScopeFilter.Global =>
        session.execute(Statements.pageGlobal)((names, access, excluded, after, limit))
      case ReferenceScopeFilter.Organization(org) =>
        session.execute(Statements.pageOrg)((names, access, excluded, org, after, limit))
      case ReferenceScopeFilter.Snapshot(snapshotId) =>
        session.execute(Statements.pageSnapshot)(
          (names, access, excluded, snapshotId, after, limit)
        )
      case ReferenceScopeFilter.Document(documentId) =>
        session.execute(Statements.pageDocument)(
          (names, access, excluded, documentId, after, limit)
        )
    }

  private object Statements {
    // Every totals & page query joins `snapshot s` with `s.status = 'ready'` (spec §2, §4):
    // partial (`ingesting`), `failed`, and retained `superseded` snapshots must never inflate
    // reference counts or surface in postings.
    //
    // Each also reads a symbol under every one of its names (ADR 0051): `names` pairs a
    // requested key with the keys it is counted under, and a document's postings under
    // several of them are one row. A source two builds share is one document with a
    // symbol for each build at every position (ADR 0049), so its two postings describe
    // the same occurrences: the larger count stands, not their sum.

    /** `(root_key, member_key)` rows out of [[Names]]. */
    private val names: skunk.Fragment[Names] =
      sql"""(SELECT decode(n.root, 'hex') AS root_key, decode(n.member, 'hex') AS member_key
               FROM unnest(${_text}, ${_text}) AS n(root, member))"""

    /** The one snapshot that stands for a repository when references are added up across
      * repositories (ADR 0027): the `ready` head of its default branch. Spelled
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

    val totalsGlobal: skunk.Query[(Names, RepoAccess, ExcludedRepository), (Digest128, Int)] =
      sql"""SELECT root_key, COALESCE(SUM(refs), 0)::int FROM (
            SELECT k.root_key, sd.document_id, MAX(sd.ref_count) AS refs
              FROM $names k
              JOIN symbol_document sd ON sd.symbol_key = k.member_key
              JOIN snapshot s ON s.id = sd.snapshot_id
              JOIN repo r ON r.id = sd.repo_id
             WHERE s.status = 'ready'
               AND #$DefaultBranchHead
               AND ${RepoAccess.visible("r")}
               AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
             GROUP BY k.root_key, sd.document_id) per_document
             GROUP BY root_key"""
        .query(Codecs.digest128 *: int4)

    val totalsOrg: skunk.Query[(Names, RepoAccess, ExcludedRepository, String), (Digest128, Int)] =
      sql"""SELECT root_key, COALESCE(SUM(refs), 0)::int FROM (
            SELECT k.root_key, sd.document_id, MAX(sd.ref_count) AS refs
              FROM $names k
              JOIN symbol_document sd ON sd.symbol_key = k.member_key
              JOIN snapshot s ON s.id = sd.snapshot_id
              JOIN repo r ON r.id = sd.repo_id
             WHERE s.status = 'ready'
               AND #$DefaultBranchHead
               AND ${RepoAccess.visible("r")}
               AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
               AND lower(r.ghe_org) = lower($text)
             GROUP BY k.root_key, sd.document_id) per_document
             GROUP BY root_key"""
        .query(Codecs.digest128 *: int4)

    val totalsSnapshot: skunk.Query[
      (Names, RepoAccess, ExcludedRepository, SnapshotId),
      (Digest128, Int)
    ] =
      sql"""SELECT root_key, COALESCE(SUM(refs), 0)::int FROM (
            SELECT k.root_key, sd.document_id, MAX(sd.ref_count) AS refs
              FROM $names k
              JOIN symbol_document sd ON sd.symbol_key = k.member_key
              JOIN snapshot s ON s.id = sd.snapshot_id
              JOIN repo r ON r.id = sd.repo_id
             WHERE s.status = 'ready'
               AND ${RepoAccess.visible("r")}
               AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
               AND sd.snapshot_id = ${Codecs.snapshotId}
             GROUP BY k.root_key, sd.document_id) per_document
             GROUP BY root_key"""
        .query(Codecs.digest128 *: int4)

    val totalsDocument: skunk.Query[
      (Names, RepoAccess, ExcludedRepository, DocumentId),
      (Digest128, Int)
    ] =
      sql"""SELECT root_key, COALESCE(SUM(refs), 0)::int FROM (
            SELECT k.root_key, sd.document_id, MAX(sd.ref_count) AS refs
              FROM $names k
              JOIN symbol_document sd ON sd.symbol_key = k.member_key
              JOIN snapshot s ON s.id = sd.snapshot_id
              JOIN repo r ON r.id = sd.repo_id
             WHERE s.status = 'ready'
               AND ${RepoAccess.visible("r")}
               AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
               AND sd.document_id = ${Codecs.documentId}
             GROUP BY k.root_key, sd.document_id) per_document
             GROUP BY root_key"""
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

    val pageGlobal: skunk.Query[
      (Names, RepoAccess, ExcludedRepository, Long, Int),
      (Digest128, ReferencePostingRow)
    ] =
      sql"""SELECT symbol_key, repo_id, org, name, document_id, path, blob_uri, ref_count,
                   commit_sha, ref, tracked
              FROM (
                SELECT k.root_key AS symbol_key, r.id AS repo_id, r.ghe_org AS org,
                       r.ghe_name AS name, doc.id AS document_id, doc.relative_path AS path,
                       doc.occurrence_blob_uri AS blob_uri, MAX(sd.ref_count) AS ref_count,
                       s.commit_sha AS commit_sha, s.ref AS ref, doc.tracked AS tracked,
                       row_number() OVER (PARTITION BY k.root_key ORDER BY doc.id) AS rn
                  FROM $names k
                  JOIN symbol_document sd ON sd.symbol_key = k.member_key
                  JOIN document doc ON doc.id = sd.document_id
                  JOIN snapshot s ON s.id = sd.snapshot_id
                  JOIN repo r ON r.id = sd.repo_id
                 WHERE s.status = 'ready'
                   AND #$DefaultBranchHead
                   AND ${RepoAccess.visible("r")}
                   AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
                   AND sd.ref_count > 0
                   AND doc.id > $int8
                 GROUP BY k.root_key, r.id, doc.id, s.id
              ) ranked
             WHERE rn <= $int4
             ORDER BY symbol_key, document_id"""
        .query(pageDecoder)

    val pageOrg: skunk.Query[
      (Names, RepoAccess, ExcludedRepository, String, Long, Int),
      (Digest128, ReferencePostingRow)
    ] =
      sql"""SELECT symbol_key, repo_id, org, name, document_id, path, blob_uri, ref_count,
                   commit_sha, ref, tracked
              FROM (
                SELECT k.root_key AS symbol_key, r.id AS repo_id, r.ghe_org AS org,
                       r.ghe_name AS name, doc.id AS document_id, doc.relative_path AS path,
                       doc.occurrence_blob_uri AS blob_uri, MAX(sd.ref_count) AS ref_count,
                       s.commit_sha AS commit_sha, s.ref AS ref, doc.tracked AS tracked,
                       row_number() OVER (PARTITION BY k.root_key ORDER BY doc.id) AS rn
                  FROM $names k
                  JOIN symbol_document sd ON sd.symbol_key = k.member_key
                  JOIN document doc ON doc.id = sd.document_id
                  JOIN snapshot s ON s.id = sd.snapshot_id
                  JOIN repo r ON r.id = sd.repo_id
                 WHERE s.status = 'ready'
                   AND #$DefaultBranchHead
                   AND ${RepoAccess.visible("r")}
                   AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
                   AND lower(r.ghe_org) = lower($text)
                   AND sd.ref_count > 0
                   AND doc.id > $int8
                 GROUP BY k.root_key, r.id, doc.id, s.id
              ) ranked
             WHERE rn <= $int4
             ORDER BY symbol_key, document_id"""
        .query(pageDecoder)

    val pageSnapshot: skunk.Query[
      (Names, RepoAccess, ExcludedRepository, SnapshotId, Long, Int),
      (Digest128, ReferencePostingRow)
    ] =
      sql"""SELECT symbol_key, repo_id, org, name, document_id, path, blob_uri, ref_count,
                   commit_sha, ref, tracked
              FROM (
                SELECT k.root_key AS symbol_key, r.id AS repo_id, r.ghe_org AS org,
                       r.ghe_name AS name, doc.id AS document_id, doc.relative_path AS path,
                       doc.occurrence_blob_uri AS blob_uri, MAX(sd.ref_count) AS ref_count,
                       s.commit_sha AS commit_sha, s.ref AS ref, doc.tracked AS tracked,
                       row_number() OVER (PARTITION BY k.root_key ORDER BY doc.id) AS rn
                  FROM $names k
                  JOIN symbol_document sd ON sd.symbol_key = k.member_key
                  JOIN document doc ON doc.id = sd.document_id
                  JOIN snapshot s ON s.id = sd.snapshot_id
                  JOIN repo r ON r.id = sd.repo_id
                 WHERE s.status = 'ready'
                   AND ${RepoAccess.visible("r")}
                   AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
                   AND sd.snapshot_id = ${Codecs.snapshotId}
                   AND sd.ref_count > 0
                   AND doc.id > $int8
                 GROUP BY k.root_key, r.id, doc.id, s.id
              ) ranked
             WHERE rn <= $int4
             ORDER BY symbol_key, document_id"""
        .query(pageDecoder)

    val pageDocument: skunk.Query[
      (Names, RepoAccess, ExcludedRepository, DocumentId, Long, Int),
      (Digest128, ReferencePostingRow)
    ] =
      sql"""SELECT symbol_key, repo_id, org, name, document_id, path, blob_uri, ref_count,
                   commit_sha, ref, tracked
              FROM (
                SELECT k.root_key AS symbol_key, r.id AS repo_id, r.ghe_org AS org,
                       r.ghe_name AS name, doc.id AS document_id, doc.relative_path AS path,
                       doc.occurrence_blob_uri AS blob_uri, MAX(sd.ref_count) AS ref_count,
                       s.commit_sha AS commit_sha, s.ref AS ref, doc.tracked AS tracked,
                       row_number() OVER (PARTITION BY k.root_key ORDER BY doc.id) AS rn
                  FROM $names k
                  JOIN symbol_document sd ON sd.symbol_key = k.member_key
                  JOIN document doc ON doc.id = sd.document_id
                  JOIN snapshot s ON s.id = sd.snapshot_id
                  JOIN repo r ON r.id = sd.repo_id
                 WHERE s.status = 'ready'
                   AND ${RepoAccess.visible("r")}
                   AND lower(r.ghe_org || '/' || r.ghe_name) IS DISTINCT FROM ${text.opt}
                   AND sd.document_id = ${Codecs.documentId}
                   AND sd.ref_count > 0
                   AND doc.id > $int8
                 GROUP BY k.root_key, r.id, doc.id, s.id
              ) ranked
             WHERE rn <= $int4
             ORDER BY symbol_key, document_id"""
        .query(pageDecoder)
  }
}
