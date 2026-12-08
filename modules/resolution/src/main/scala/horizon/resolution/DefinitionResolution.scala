package horizon.resolution

import cats.effect.IO
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.db.*
import horizon.scip.{Digest128, RepoId}

/** Spec §2, "where is this defined?", as the five-step algorithm the section spells out:
  *
  *   1. local — a definition inside the referencing snapshot wins outright.
  *   2. stop on the sentinel — a `. .` symbol is repo-local and must never be joined on
  *      beyond the snapshot that referenced it (notes §8, spec §7 requirement 1).
  *   3. exact — `symbol_hash`, across every `ready` snapshot. Precise by construction,
  *      because the hash includes the version a reference names.
  *   4. approximate — `symbol_key` (version-stripped) when step 3 misses, ranked by
  *      "highest version ≤ the one requested, else newest" ([[VersionOrder]]).
  *   5. ACL — the caller's `visible` predicate, applied to whatever step 1/3/4 found.
  *      Nothing found and nothing visible look identical on purpose (spec §5): a denied
  *      candidate does not fall through to the next-best one, it resolves to nothing.
  *
  * Pure logic over the existing schema: no migration, no new table. `visible` is an
  * injection point for the per-viewer ACL check spec §5 describes, with no default: a
  * caller must say what it allows. The API does not call this class; its batched sibling
  * `horizon.api.datasources.DefinitionDataSource` filters with `RepoAccess` in SQL
  * instead (ADR 0013).
  */
final class DefinitionResolution private (session: Session[IO]) {

  /** `symbolId` is already-interned — the id of the row `symbol` holds for whatever was
    * referenced, keyed by its exact `symbol_hash`. Turning raw occurrence text into that
    * id is one hash-and-lookup against `horizon.scip.SymbolKeys` plus this id's own
    * `symbol_hash` column, which belongs with whatever reads an occurrence rather than
    * with the resolution algorithm itself.
    */
  def resolve(
      symbolId: SymbolId,
      fromSnapshot: SnapshotId,
      visible: RepoId => IO[Boolean]
  ): IO[Option[ResolvedDefinition]] =
    session.option(Statements.symbolMeta)(symbolId).flatMap {
      case None       => IO.pure(None)
      case Some(meta) => resolveFor(meta, fromSnapshot).flatMap(filterAcl(_, visible))
    }

  private def resolveFor(
      meta: SymbolMeta,
      fromSnapshot: SnapshotId
  ): IO[Option[ResolvedDefinition]] =
    session.option(Statements.local)((meta.id, fromSnapshot)).flatMap {
      case Some(found) => IO.pure(Some(found.withPrecision(ResolutionPrecision.Exact)))
      case None        =>
        if meta.isSentinelPackage then IO.pure(None)
        else
          session.option(Statements.exact)(meta.id).flatMap {
            case Some(found) => IO.pure(Some(found.withPrecision(ResolutionPrecision.Exact)))
            case None        => approximate(meta)
          }
    }

  private def approximate(meta: SymbolMeta): IO[Option[ResolvedDefinition]] =
    session
      .execute(Statements.approximateCandidates)(meta.symbolKey)
      .map(rank(_, meta.pkgVersion))

  private def rank(
      candidates: List[ApproximateCandidate],
      target: String
  ): Option[ResolvedDefinition] =
    VersionOrder
      .pickBest(candidates.map(c => c.pkgVersion -> c.found), target)
      .map(_.withPrecision(ResolutionPrecision.Approximate))

  private def filterAcl(
      result: Option[ResolvedDefinition],
      visible: RepoId => IO[Boolean]
  ): IO[Option[ResolvedDefinition]] =
    result match {
      case None           => IO.pure(None)
      case Some(resolved) => visible(resolved.repoId).map(Option.when(_)(resolved))
    }
}

object DefinitionResolution {
  def sql(session: Session[IO]): DefinitionResolution = new DefinitionResolution(session)
}

/** [[symbolKey]] and [[pkgVersion]] drive step 4, [[isSentinelPackage]] drives step 2. */
private final case class SymbolMeta(
    id: SymbolId,
    symbolKey: Digest128,
    pkgVersion: String,
    isSentinelPackage: Boolean
)

/** One `definition` row, with the `repo_id` its owning snapshot joins to — the only
  * field step 5's ACL check needs that `definition` itself does not carry.
  */
private final case class FoundDefinition(
    repoId: RepoId,
    snapshotId: SnapshotId,
    documentId: DocumentId,
    startLine: Int,
    startCharacter: Int,
    endLine: Int,
    endCharacter: Int
) {
  def withPrecision(precision: ResolutionPrecision): ResolvedDefinition =
    ResolvedDefinition(
      repoId,
      snapshotId,
      documentId,
      startLine,
      startCharacter,
      endLine,
      endCharacter,
      precision
    )
}

private final case class ApproximateCandidate(pkgVersion: String, found: FoundDefinition)

/** EXACT (step 3) or APPROXIMATE (step 4) — spec §6's `ResolutionPrecision`, named here
  * because the algorithm is what decides it. Never silently conflated: an approximate hit
  * may carry a drifted signature or a renumbered overload (spec §7).
  */
enum ResolutionPrecision {
  case Exact
  case Approximate
}

final case class ResolvedDefinition(
    repoId: RepoId,
    snapshotId: SnapshotId,
    documentId: DocumentId,
    startLine: Int,
    startCharacter: Int,
    endLine: Int,
    endCharacter: Int,
    precision: ResolutionPrecision
)

private object Statements {

  private val foundDefinition: Decoder[FoundDefinition] =
    (Codecs.repoId *: Codecs.snapshotId *: Codecs.documentId *: int4 *: int4 *: int4 *: int4)
      .map(FoundDefinition.apply)

  val symbolMeta: Query[SymbolId, SymbolMeta] =
    sql"""SELECT id, symbol_key, pkg_version, is_sentinel_package
            FROM symbol
           WHERE id = ${Codecs.symbolId}"""
      .query(Codecs.symbolId *: Codecs.digest128 *: text *: bool)
      .map { case (id, key, version, sentinel) => SymbolMeta(id, key, version, sentinel) }

  /** Step 1. Scoped to one snapshot, so no `status` filter is needed beyond it being the
    * one the caller is already reading from — and deterministic, per the schema's own
    * comment on `definition`: a sentinel symbol can legitimately have two definitions in
    * one snapshot (several source sets, same unqualified name), and this is where that
    * gets picked rather than silently dropped.
    */
  val local: Query[(SymbolId, SnapshotId), FoundDefinition] =
    sql"""SELECT s.repo_id, d.snapshot_id, d.document_id, d.sl, d.sc, d.el, d.ec
            FROM definition d
            JOIN snapshot s ON s.id = d.snapshot_id
           WHERE d.symbol_id = ${Codecs.symbolId} AND d.snapshot_id = ${Codecs.snapshotId}
             AND s.status = 'ready'
           ORDER BY d.document_id, d.sl, d.sc
           LIMIT 1""".query(foundDefinition)

  /** Step 3. "across release snapshots and default-branch heads alike" (spec §2) — a
    * feature-branch head must not win here, or two unrelated PRs touching the same symbol
    * would resolve into each other. `(s.kind = 'release')` sorts `branch_head` first: both
    * are equally exact, but a `release` snapshot carries no occurrences (spec §3's "known
    * cliff" — the file is reachable but not itself navigable), so prefer whichever match
    * lets the caller keep going.
    */
  val exact: Query[SymbolId, FoundDefinition] =
    sql"""SELECT s.repo_id, d.snapshot_id, d.document_id, d.sl, d.sc, d.el, d.ec
            FROM definition d
            JOIN snapshot s ON s.id = d.snapshot_id
            JOIN repo r ON r.id = s.repo_id
           WHERE d.symbol_id = ${Codecs.symbolId} AND s.status = 'ready'
             AND (s.kind = 'release' OR s.ref = 'refs/heads/' || r.default_branch)
           ORDER BY (s.kind = 'release'), s.indexed_at DESC NULLS LAST, d.document_id, d.sl, d.sc
           LIMIT 1""".query(foundDefinition)

  /** Step 4's candidate pool: one row per distinct symbol sharing the requested
    * version-stripped key — which, since `symbol_key` already drops the version, means
    * one row per version that defines this API. `NOT sym.is_sentinel_package` is belt and
    * suspenders: a sentinel symbol's key is itself repo-scoped (notes §8), so this would
    * already only ever match within one repository, but the invariant this algorithm
    * depends on (step 2 never falling through to here) is worth stating twice.
    *
    * Newest snapshot first, because [[VersionOrder.pickBest]] cannot order commit
    * revisions and takes the first one it is given.
    */
  val approximateCandidates: Query[Digest128, ApproximateCandidate] =
    sql"""SELECT pkg_version, repo_id, snapshot_id, document_id, sl, sc, el, ec
            FROM (SELECT DISTINCT ON (sym.id)
                         sym.pkg_version, s.repo_id, d.snapshot_id, d.document_id,
                         d.sl, d.sc, d.el, d.ec, s.indexed_at
                    FROM symbol sym
                    JOIN definition d ON d.symbol_id = sym.id
                    JOIN snapshot s ON s.id = d.snapshot_id
                    JOIN repo r ON r.id = s.repo_id
                   WHERE sym.symbol_key = ${Codecs.digest128} AND NOT sym.is_sentinel_package
                     AND s.status = 'ready'
                     AND (s.kind = 'release' OR s.ref = 'refs/heads/' || r.default_branch)
                   ORDER BY sym.id, (s.kind = 'release'), s.indexed_at DESC NULLS LAST,
                            d.document_id, d.sl, d.sc) candidate
           ORDER BY indexed_at DESC NULLS LAST, snapshot_id DESC"""
      .query(text *: foundDefinition)
      .map { case (version, found) => ApproximateCandidate(version, found) }
}
