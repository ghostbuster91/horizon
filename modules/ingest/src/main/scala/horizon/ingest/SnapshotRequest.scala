package horizon.ingest

import horizon.db.{DependencyScope, GheRepoId, SnapshotId, SnapshotKind, Visibility}
import horizon.scip.index.ScipMetadata

/** The repository an index belongs to, as GHE describes it.
  *
  * The `repo` row is resolved or created from this (spec §4). The identity is GHE's own
  * id for the repository where the row has one (ADR 0023), and `(org, name)`
  * case-insensitively where it does not yet; everything else, the name included, is
  * refreshed by each upload's handshake, because a repository can be renamed, made
  * private or move its default branch between commits. Ingest itself only resolves the row
  * (`SnapshotWriter.resolveRepo`).
  */
final case class RepoCoordinates(
    org: String,
    name: String,
    defaultBranch: String,
    visibility: Visibility,
    /** GHE's own id for the repository (ADR 0023). An upload always brings it; `None` is a
      * row no upload has given one yet, or a caller that reaches ingest without an upload.
      */
    gheId: Option[GheRepoId] = None
)

/** One ingest job's inputs, other than the index itself.
  *
  * `kind` drives the storage profile: a `release` snapshot gets symbols, definitions and
  * `package_provided_by` only — no postings, no occurrence blobs (spec §3). Getting that
  * wrong in either direction is expensive: a release with full data costs storage
  * indefinitely, and a branch head without postings is a repository nobody can search.
  *
  * `fromProtectedRef` is GHE's word that the upload came from an Actions job on a ref GHE
  * protects (the OIDC token's `ref_protected`). With the ref, it decides what this
  * snapshot may replace and what may replace it (ADR 0026). `false` is every upload GHE
  * does not vouch for in that way.
  *
  * `dependencies` is the build's resolved dependency list as the upload sent it (ADR
  * 0036). `None` is an upload that sent none, which is not the same as an empty list: a
  * query over dependencies reports the first as unknown and the second as depending on
  * nothing.
  *
  * `untrackedPaths` is the indexed files git does not track at the commit, normalized as
  * `document.relative_path` is (ADR 0046). `None` is not known, and leaves every document's
  * `tracked` null; otherwise a document is tracked unless it is named here.
  */
final case class SnapshotRequest(
    repo: RepoCoordinates,
    commitSha: String,
    ref: String,
    kind: SnapshotKind,
    metadata: ScipMetadata,
    fromProtectedRef: Boolean = false,
    dependencies: Option[Vector[ResolvedDependency]] = None,
    untrackedPaths: Option[Set[String]] = None
) {

  /** What `document.tracked` says of the file at `path`, a normalized path (ADR 0046). */
  def tracked(path: String): Option[Boolean] = untrackedPaths.map(!_.contains(path))

  /** A tag's upload: how a release is cut, whether or not GHE protects the tag. */
  def fromTag: Boolean = ref.startsWith("refs/tags/")

  /** A pull request's upload. Its commit is the job's word alone (ADR 0025), so it is the
    * one upload that replaces nothing another ref uploaded.
    */
  def fromPullRequest: Boolean = ref.startsWith("refs/pull/")

  /** Whether this upload may replace a snapshot uploaded from a protected ref (ADR 0026):
    * one from a protected ref itself, or from a tag, since a release has to be able to
    * take the commit `main` already indexed.
    */
  def replacesProtected: Boolean = fromProtectedRef || fromTag
}

/** A package a build resolved (ADR 0036), as a `package` row names it:
  * `maven/<group>/<artifact>` and its version, the same name and version a SCIP symbol's
  * coordinates carry (scip-notes §9). `scope` is where the build put it, when the build tool
  * said.
  */
final case class ResolvedDependency(
    name: String,
    version: String,
    scope: Option[DependencyScope] = None
)

object ResolvedDependency {

  /** One entry per package and version: several projects of one build resolve the same
    * one, perhaps in different scopes, and the one closest to shipping it stands.
    */
  def merge(dependencies: Vector[ResolvedDependency]): Vector[ResolvedDependency] =
    dependencies
      .groupMapReduce(d => (d.name, d.version))(identity)((a, b) =>
        a.copy(scope = DependencyScope.widest(a.scope, b.scope))
      )
      .values
      .toVector
      .sortBy(d => (d.name, d.version))

  /** A scope as the set-based inserts pass it: Skunk's text arrays carry no nulls, so none
    * is `''`, which the statement turns back into null.
    */
  def scopeColumn(dependency: ResolvedDependency): String =
    dependency.scope.fold("")(_.wireName)
}

/** Where an ingest's snapshot row came from ([[SnapshotWriter.replaceSnapshot]]). */
enum SnapshotPlacement {

  /** The commit's snapshot, whichever upload it came from. */
  def id: SnapshotId

  /** A new row, in place of whatever this commit had: the ingest writes into it. */
  case Created(id: SnapshotId)

  /** The commit's snapshot is not this upload's to replace, so it stands and nothing is
    * written (ADR 0026).
    */
  case Kept(id: SnapshotId)
}

/** What an ingest actually wrote. Returned rather than logged, so a caller — the job queue,
  * a test, a CLI — can assert on it.
  */
final case class IngestSummary(
    snapshotId: SnapshotId,
    /** The commit's existing snapshot was kept and nothing was written
      * ([[SnapshotPlacement.Kept]]); `snapshotId` is that snapshot's.
      */
    kept: Boolean,
    documents: Int,
    symbols: Int,
    definitions: Int,
    postings: Int,
    relationships: Int,
    blobs: Int,
    /** Documents whose source text was stored (ADR 0014). */
    sources: Int,
    warnings: Int,
    sentinelRatio: Double
)

object IngestSummary {

  /** An ingest that wrote nothing, because `existing` is not its upload's to replace. */
  def kept(existing: SnapshotId): IngestSummary =
    IngestSummary(
      snapshotId = existing,
      kept = true,
      documents = 0,
      symbols = 0,
      definitions = 0,
      postings = 0,
      relationships = 0,
      blobs = 0,
      sources = 0,
      warnings = 0,
      sentinelRatio = 0.0
    )

  /** What the job of a kept snapshot tells its uploader, in `ingest_job.last_error`. The
    * job is `ready`, since the commit is indexed; this says why not by its own upload.
    */
  val KeptNote: String =
    "not ingested: this commit already has a snapshot this upload does not replace. A " +
      "branch's upload does not replace one from a protected ref, and a pull request's " +
      "replaces only its own (ADR 0026)"
}
