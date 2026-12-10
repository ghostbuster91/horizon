package horizon.api.datasources

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.Session
import skunk.codec.all.*
import skunk.implicits.*
import zio.Chunk
import zio.query.{DataSource, Request}

import horizon.api.{Bridge, GqlResolutionPrecision, RepoAccess}
import horizon.db.*
import horizon.resolution.{ResolvableSnapshots, SymbolNames, VersionOrder}
import horizon.scip.{Digest128, RepoId}

/** The GraphQL-facing half of spec §2's resolution algorithm — a batched sibling of
  * `horizon.resolution.DefinitionResolution`, not a replacement for it. That class is one
  * call, one symbol, correctness proven against a real Postgres (its own suite); this one
  * exists because spec §6 names the fan-out explicitly: "`[Occurrence] → Symbol →
  * definition]`... fans out to thousands of lookups," and a document view asking every
  * occurrence's symbol for its definition cannot mean one `resolve` call per occurrence.
  *
  * Same steps (local, exact and a stated copy's exact, approximate under every name of the
  * symbol's package — sentinel symbols stop at step 2, same as there), batched per distinct
  * `fromSnapshot` in one request chunk: one `IN (...)` query per step per snapshot,
  * covering every requested symbol at once, rather than per symbol. The names are ADR
  * 0051's, read through `horizon.resolution.SymbolNames`.
  * Visibility is filtered in SQL by the request's [[RepoAccess]] directly in each step's
  * join, per spec §5's "filtering happens in SQL, not after".
  */
final case class ResolvedDefinitionView(
    /** The symbol this definition is of: the one asked for, or, for an answer through a
      * copy, an alias or another version, the symbol found in its place. Its relationships
      * are read from [[snapshotId]] under this id (ADR 0053).
      */
    symbolId: SymbolId,
    repoId: RepoId,
    repoOrg: String,
    snapshotId: SnapshotId,
    documentId: DocumentId,
    startLine: Int,
    startCharacter: Int,
    endLine: Int,
    endCharacter: Int,
    precision: GqlResolutionPrecision,
    documentation: Vector[String],
    signatureText: Option[String]
)

/** `fromSnapshot` is `None` for a definition asked of a bare `Symbol` with no originating
  * snapshot (the top-level `symbol(text)` query) — step 1 (local) only makes sense
  * relative to a snapshot that referenced the symbol, so it is simply skipped for those.
  */
final case class DefinitionRequest(
    symbolId: SymbolId,
    fromSnapshot: Option[SnapshotId],
    access: RepoAccess
) extends Request[Throwable, Option[ResolvedDefinitionView]]

object DefinitionDataSource {

  def live(
      pool: Resource[IO, Session[IO]]
  )(using Bridge.Runner): DataSource[Any, DefinitionRequest] =
    DataSource.fromFunctionBatchedZIO("Definition") { (requests: Chunk[DefinitionRequest]) =>
      Bridge.task(resolveAll(pool, requests.toList)).map { byRequest =>
        requests.map(request => byRequest.getOrElse(request, None))
      }
    }

  private def resolveAll(
      pool: Resource[IO, Session[IO]],
      requests: List[DefinitionRequest]
  ): IO[Map[DefinitionRequest, Option[ResolvedDefinitionView]]] =
    pool.use { session =>
      requests
        .groupBy(request => (request.fromSnapshot, request.access))
        .toList
        .traverse { case ((fromSnapshot, access), group) =>
          resolveGroup(session, fromSnapshot, access, group.map(_.symbolId).distinct)
        }
        .map(_.flatten.toMap)
    }

  private def resolveGroup(
      session: Session[IO],
      fromSnapshot: Option[SnapshotId],
      access: RepoAccess,
      symbolIds: List[SymbolId]
  ): IO[List[(DefinitionRequest, Option[ResolvedDefinitionView])]] =
    for {
      meta  <- fetchMeta(session, symbolIds)
      local <- fromSnapshot.fold(IO.pure(Map.empty[SymbolId, Found]))(snapshot =>
                 fetchLocal(session, snapshot, access, symbolIds)
               )
      afterLocal = symbolIds.filterNot(local.contains)
      // A sentinel symbol stops here, same as step 2 of `DefinitionResolution`: it must
      // never join beyond the snapshot that referenced it. Missing metadata (should not
      // happen — the id came from a prior lookup — but defensive) stops the same way.
      exactCandidates = afterLocal.filter(id => !meta.get(id).forall(_.isSentinelPackage))
      exact          <- fetchExact(session, access, exactCandidates)
      afterExact      = exactCandidates.filterNot(exact.contains)
      copied         <- fetchCopied(session, access, afterExact, meta)
      afterCopied     = afterExact.filterNot(copied.contains)
      approximate    <- fetchApproximate(session, access, afterCopied, meta)
    } yield symbolIds.map { id =>
      val result = local
        .get(id)
        .orElse(exact.get(id))
        .orElse(copied.get(id))
        .map(_.toView(GqlResolutionPrecision.EXACT))
        .orElse(approximate.get(id).map(_.toView(GqlResolutionPrecision.APPROXIMATE)))
      DefinitionRequest(id, fromSnapshot, access) -> result
    }

  private final case class Meta(
      symbolKey: Digest128,
      pkgVersion: String,
      isSentinelPackage: Boolean,
      /** The symbol string, which its other names are computed from (ADR 0051). */
      text: String
  )

  private final case class Found(
      symbolId: SymbolId,
      repoId: RepoId,
      repoOrg: String,
      snapshotId: SnapshotId,
      documentId: DocumentId,
      startLine: Int,
      startCharacter: Int,
      endLine: Int,
      endCharacter: Int,
      documentation: Vector[String],
      signatureText: Option[String]
  ) {
    def toView(precision: GqlResolutionPrecision): ResolvedDefinitionView =
      ResolvedDefinitionView(
        symbolId,
        repoId,
        repoOrg,
        snapshotId,
        documentId,
        startLine,
        startCharacter,
        endLine,
        endCharacter,
        precision,
        documentation,
        signatureText
      )
  }

  private def fetchMeta(session: Session[IO], ids: List[SymbolId]): IO[Map[SymbolId, Meta]] =
    if ids.isEmpty then IO.pure(Map.empty)
    else session.execute(Statements.meta(ids.size))(ids).map(_.toMap)

  private def fetchLocal(
      session: Session[IO],
      snapshot: SnapshotId,
      access: RepoAccess,
      ids: List[SymbolId]
  ): IO[Map[SymbolId, Found]] =
    if ids.isEmpty then IO.pure(Map.empty)
    else session.execute(Statements.local(ids.size))((snapshot, ids, access)).map(_.toMap)

  private def fetchExact(
      session: Session[IO],
      access: RepoAccess,
      ids: List[SymbolId]
  ): IO[Map[SymbolId, Found]] =
    if ids.isEmpty then IO.pure(Map.empty)
    else session.execute(Statements.exact(ids.size))((ids, access)).map(_.toMap)

  /** The exact step again, for each still-missing symbol as the packages its own is
    * stated to carry spell it (a copy, ADR 0051 decision 8). The answer is exact: the
    * producer says it is the same code at that version.
    */
  private def fetchCopied(
      session: Session[IO],
      access: RepoAccess,
      ids: List[SymbolId],
      meta: Map[SymbolId, Meta]
  ): IO[Map[SymbolId, Found]] = {
    val symbols =
      ids.flatMap(id => meta.get(id).flatMap(m => SymbolNames.global(m.text)).map(id -> _))
    if symbols.isEmpty then IO.pure(Map.empty)
    else
      for {
        carried <- SymbolNames.sql(session).carried(symbols)
        found   <- fetchExact(session, access, carried.values.flatten.toList.distinct)
      } yield carried.flatMap { (id, candidates) =>
        candidates.sortBy(_.value).collectFirst(Function.unlift(found.get)).map(id -> _)
      }
  }

  /** Step 4: one query across every still-missing symbol's version-stripped key, and the
    * key of the same symbol under each name aliased to its package (ADR 0051 decision 5),
    * then ranked per symbol in Scala with the same rule `DefinitionResolution` uses —
    * "highest version ≤ the one requested, else newest" (`VersionOrder`) — because the
    * ranking target (each symbol's own `pkg_version`) differs per symbol and cannot be
    * pushed into one shared `ORDER BY`. A symbol's own key is ranked first, so that among
    * equal versions its own package answers.
    */
  private def fetchApproximate(
      session: Session[IO],
      access: RepoAccess,
      ids: List[SymbolId],
      meta: Map[SymbolId, Meta]
  ): IO[Map[SymbolId, Found]] = {
    val own = ids.flatMap(meta.get).map(_.symbolKey).distinct
    if own.isEmpty then IO.pure(Map.empty)
    else
      for {
        aliases    <- SymbolNames.sql(session).aliasKeys(own)
        keys        = (own ++ aliases.values.flatten).distinct
        candidates <- session.execute(Statements.approximate(keys.size))((keys, access))
        byKey       = candidates.groupMap(_._1)(_._2)
      } yield ids.flatMap { id =>
        meta.get(id).flatMap { m =>
          val names =
            m.symbolKey :: aliases.getOrElse(m.symbolKey, Set.empty).toList.sortBy(_.toHex)
          rank(names.flatMap(byKey.getOrElse(_, Nil)), m.pkgVersion).map(id -> _)
        }
      }.toMap
  }

  /** `VersionOrder.pickBest` is the same ranking rule `DefinitionResolution.rank` uses —
    * shared rather than reimplemented here.
    */
  private def rank(candidates: List[(String, Found)], target: String): Option[Found] =
    VersionOrder.pickBest(candidates, target)

  private object Statements {
    private val foundDecoder: skunk.Decoder[Found] =
      (Codecs.symbolId *: Codecs.repoId *: text *: Codecs.snapshotId *: Codecs.documentId *:
        int4 *: int4 *: int4 *: int4 *: _text *: text.opt).map {
        case (symbol, repo, org, snapshot, document, sl, sc, el, ec, docs, sig) =>
          Found(symbol, repo, org, snapshot, document, sl, sc, el, ec, docs.flattenTo(Vector), sig)
      }

    def meta(size: Int): skunk.Query[List[SymbolId], (SymbolId, Meta)] =
      sql"""SELECT id, symbol_key, pkg_version, is_sentinel_package, symbol_text
              FROM symbol
             WHERE id IN (${Codecs.symbolId.list(size)})"""
        .query(Codecs.symbolId *: Codecs.digest128 *: text *: bool *: text)
        .map { case (id, key, version, sentinel, text) => id -> Meta(key, version, sentinel, text) }

    def local(
        size: Int
    ): skunk.Query[(SnapshotId, List[SymbolId], RepoAccess), (SymbolId, Found)] =
      sql"""SELECT DISTINCT ON (d.symbol_id)
                   d.symbol_id, d.symbol_id, r.id, r.ghe_org, d.snapshot_id, d.document_id,
                   d.sl, d.sc, d.el, d.ec, d.documentation, d.signature_text
              FROM definition d
              JOIN snapshot s ON s.id = d.snapshot_id
              JOIN repo r ON r.id = s.repo_id
             WHERE d.snapshot_id = ${Codecs.snapshotId}
               AND d.symbol_id IN (${Codecs.symbolId.list(size)})
               AND s.status = 'ready' AND ${RepoAccess.visible("r")}
             ORDER BY d.symbol_id, d.document_id, d.sl, d.sc"""
        .query(Codecs.symbolId *: foundDecoder)

    def exact(size: Int): skunk.Query[(List[SymbolId], RepoAccess), (SymbolId, Found)] =
      sql"""SELECT DISTINCT ON (d.symbol_id)
                   d.symbol_id, d.symbol_id, r.id, r.ghe_org, d.snapshot_id, d.document_id,
                   d.sl, d.sc, d.el, d.ec, d.documentation, d.signature_text
              FROM definition d
              JOIN snapshot s ON s.id = d.snapshot_id
              JOIN repo r ON r.id = s.repo_id
             WHERE d.symbol_id IN (${Codecs.symbolId.list(size)})
               AND s.status = 'ready' AND ${RepoAccess.visible("r")}
               AND #${ResolvableSnapshots.read("s", "r")}
             ORDER BY d.symbol_id, #${ResolvableSnapshots.headFirst("s", "r")},
                      s.indexed_at DESC NULLS LAST,
                      d.document_id, d.sl, d.sc"""
        .query(Codecs.symbolId *: foundDecoder)

    /** One row per distinct symbol sharing a requested version-stripped key — i.e. one row
      * per version that defines this API — exactly `DefinitionResolution`'s
      * `approximateCandidates`, batched over every still-missing key at once. Newest
      * snapshot first, as there: `VersionOrder.pickBest` takes the first commit revision
      * it is given, since it cannot order them.
      */
    def approximate(
        size: Int
    ): skunk.Query[(List[Digest128], RepoAccess), (Digest128, (String, Found))] =
      sql"""SELECT symbol_key, pkg_version, symbol_id, repo_id, repo_org, snapshot_id,
                   document_id, sl, sc, el, ec, documentation, signature_text
              FROM (SELECT DISTINCT ON (sym.id)
                           sym.symbol_key, sym.pkg_version, sym.id AS symbol_id,
                           r.id AS repo_id, r.ghe_org AS repo_org, d.snapshot_id,
                           d.document_id, d.sl, d.sc, d.el, d.ec, d.documentation,
                           d.signature_text, s.indexed_at
                      FROM symbol sym
                      JOIN definition d ON d.symbol_id = sym.id
                      JOIN snapshot s ON s.id = d.snapshot_id
                      JOIN repo r ON r.id = s.repo_id
                     WHERE sym.symbol_key IN (${Codecs.digest128.list(size)})
                       AND NOT sym.is_sentinel_package
                       AND s.status = 'ready' AND ${RepoAccess.visible("r")}
                       AND #${ResolvableSnapshots.read("s", "r")}
                     ORDER BY sym.id, #${ResolvableSnapshots.headFirst("s", "r")},
                              s.indexed_at DESC NULLS LAST,
                              d.document_id, d.sl, d.sc) candidate
             ORDER BY indexed_at DESC NULLS LAST, snapshot_id DESC"""
        .query(Codecs.digest128 *: text *: foundDecoder)
        .map { case (key, version, found) => key -> (version -> found) }
  }
}
