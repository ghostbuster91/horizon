package horizon.ingest

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Arrays

import horizon.db.{DependencyScope, GheRepoId, SnapshotId, SnapshotKind, Visibility}
import horizon.scip.index.{ScipMetadata, ToolInfo}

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
  * `kind` is what the upload is: a branch's head or a release. Both are ingested the same
  * way (ADR 0038, 0050), and differ in what replaces them and how long they are kept. It
  * is not always the kind of the row written: a tag's upload at a commit a branch already
  * indexed keeps that branch's head ([[SnapshotPlacement.Created]]).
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
  *
  * `tools` is what the upload said made the index, one per index `horizon upload` merged
  * (ADR 0049). They describe the snapshot and nothing else: no lookup takes one.
  *
  * `aliases` is what the upload stated about package names that are one package (ADR
  * 0051). Ingest adds the ones the index itself shows.
  */
final case class SnapshotRequest(
    repo: RepoCoordinates,
    commitSha: String,
    ref: String,
    kind: SnapshotKind,
    metadata: ScipMetadata,
    fromProtectedRef: Boolean = false,
    dependencies: Option[Vector[ResolvedDependency]] = None,
    untrackedPaths: Option[Set[String]] = None,
    tools: Vector[ToolInfo] = Vector.empty,
    aliases: Vector[PackageAlias] = Vector.empty
) {

  /** Whether this upload may state a copy that outlives its snapshot (ADR 0051 decision
    * 8): the default branch's, or a release's. A pull request's or another branch's would
    * outlast the snapshot it came with.
    */
  def statesCopies: Boolean =
    kind == SnapshotKind.Release || ref == s"refs/heads/${repo.defaultBranch}"

  /** The snapshot's `snapshot_tool` rows: what the upload declared, or, for one that
    * declared nothing (it bypassed the CLI), the one tool its index's metadata names.
    */
  def indexedBy: Vector[ToolInfo] =
    if tools.isEmpty then Vector(metadata.tool) else tools.distinct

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

/** Two package names that are builds or copies of one package (ADR 0051): `foo_3` and
  * `foo_2.13`, a library's JVM and Scala.js artifacts, a registry's bundle and the
  * namespace whose shapes it carries. An alias has no version and no direction.
  *
  * With `versions` it is a copy, which adds both: `name` at the first version carries
  * `alias` at the second, unchanged. A copy is an alias in everything an alias does, and
  * answers exactly besides.
  */
final case class PackageAlias(
    name: String,
    alias: String,
    versions: Option[(String, String)] = None
) {

  /** The pair as `snapshot_package_alias` stores it: smaller name first. */
  def pair: (String, String) = PackageAlias.ordered(name, alias)

  /** Two different names, neither the sentinel package's nor a local package's (ADR
    * 0053), which cannot be named in one (notes §8): it is not a package.
    */
  def wellFormed: Boolean =
    name != alias && PackageAlias.named(name) && PackageAlias.named(alias) &&
      versions.forall((a, b) => PackageAlias.named(a) && PackageAlias.named(b))
}

object PackageAlias {

  /** The two names, smaller first, by their UTF-8 bytes: the order of Postgres's `"C"`
    * collation, which is what `snapshot_package_alias` checks a pair by (V24).
    *
    * Not `String`'s own order, and not the database's. `String` compares UTF-16 code
    * units, which puts a character outside the basic plane before U+E000 where the bytes
    * put it after. A database orders by the collation it was created with, and RDS's
    * default ignores punctuation, so `foo-b` sorts after `fooa` there. Every pair written
    * to that table has to come through here.
    */
  def ordered(one: String, other: String): (String, String) =
    if Arrays.compareUnsigned(one.getBytes(UTF_8), other.getBytes(UTF_8)) < 0
    then (one, other)
    else (other, one)

  private def named(field: String): Boolean =
    field.nonEmpty && !horizon.scip.PackageCoordinates.isLocal(field)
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

  /** A new row, in place of whatever this commit had: the ingest writes into it. `kind` is
    * the row's, which is a branch head's for a tag's upload that kept a branch's head
    * (ADR 0050).
    */
  case Created(id: SnapshotId, kind: SnapshotKind)

  /** The commit's snapshot is not this upload's to replace, so it stands and nothing is
    * written (ADR 0026).
    */
  case Kept(id: SnapshotId)

  /** The commit's snapshot carries a release, whose contents only a tag's upload replaces
    * (ADR 0050): this branch's upload took the head and left the contents, so nothing is
    * written.
    */
  case TookHead(id: SnapshotId)

  /** The commit's snapshot carries a release that another job is still writing (ADR 0050).
    * Nothing is written and nothing is decided: the upload asks again once that job has
    * landed, and then takes the head of a release that is `ready`, or ingests in place of
    * one that failed.
    */
  case Waits(id: SnapshotId)
}

/** An upload has to wait for the release of its commit, which another job is ingesting
  * ([[SnapshotPlacement.Waits]]). Not a failure of the job: the worker puts it back in the
  * queue without spending an attempt.
  */
final case class ReleaseBeingWritten(snapshot: SnapshotId)
    extends RuntimeException(
      s"this commit's release is still being ingested (snapshot $snapshot); waiting for it"
    )

/** What an ingest actually wrote. Returned rather than logged, so a caller — the job queue,
  * a test, a CLI — can assert on it.
  */
final case class IngestSummary(
    snapshotId: SnapshotId,
    /** The commit's existing snapshot was kept and nothing was written
      * ([[SnapshotPlacement.Kept]]); `snapshotId` is that snapshot's.
      */
    kept: Boolean,
    /** Why nothing was written, for a job that is `ready` all the same. */
    note: Option[String],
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
  def kept(existing: SnapshotId): IngestSummary = unwritten(existing, KeptNote)

  /** An ingest that wrote nothing, because `existing` carries a release and its upload
    * only took the head (ADR 0050).
    */
  def tookHead(existing: SnapshotId): IngestSummary = unwritten(existing, TookHeadNote)

  private def unwritten(existing: SnapshotId, note: String): IngestSummary =
    IngestSummary(
      snapshotId = existing,
      kept = true,
      note = Some(note),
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

  /** The same for a branch's job at a commit whose snapshot carries a release. */
  val TookHeadNote: String =
    "not ingested: this commit's snapshot is a release, whose contents only a tag's upload " +
      "replaces. It is now this ref's head as well (ADR 0050)"
}
