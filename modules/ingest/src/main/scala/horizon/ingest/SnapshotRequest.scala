package horizon.ingest

import horizon.db.{SnapshotId, SnapshotKind, Visibility}
import horizon.scip.index.ScipMetadata

/** The repository an index belongs to, as GHE describes it.
  *
  * Ingest resolves or creates the `repo` row from this (spec §4). The identity is
  * `(org, name)` case-insensitively; everything else is refreshed on each upload, because
  * a repository can be renamed, made private, or move its default branch between commits.
  */
final case class RepoCoordinates(
    org: String,
    name: String,
    /** Metadata only since ADR 0014: nothing clones from it. `None` keeps whatever URL the
      * repository already has.
      */
    cloneUrl: Option[String],
    defaultBranch: String,
    visibility: Visibility
)

/** One ingest job's inputs, other than the index itself.
  *
  * `kind` drives the storage profile: a `release` snapshot gets symbols, definitions and
  * `package_provided_by` only — no postings, no occurrence blobs (spec §3). Getting that
  * wrong in either direction is expensive: a release with full data costs storage
  * indefinitely, and a branch head without postings is a repository nobody can search.
  */
final case class SnapshotRequest(
    repo: RepoCoordinates,
    commitSha: String,
    ref: String,
    kind: SnapshotKind,
    metadata: ScipMetadata
)

/** What an ingest actually wrote. Returned rather than logged, so a caller — the job queue,
  * a test, a CLI — can assert on it.
  */
final case class IngestSummary(
    snapshotId: SnapshotId,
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
