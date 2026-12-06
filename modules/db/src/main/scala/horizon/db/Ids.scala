package horizon.db

import java.util.UUID

/** Surrogate row identifiers, each its own type.
  *
  * Ingest threads four of these through the same functions — a snapshot, a document, a
  * symbol, a package — and they are all `bigint`. Distinct opaque types mean a document id
  * cannot be passed where a symbol id belongs, which is the kind of mistake that writes
  * plausible rows rather than failing.
  *
  * `RepoId` is deliberately not here: it lives in `horizon.scip`, because it participates
  * in the hash of sentinel-package symbols (spec §2, §7) and so is part of the symbol
  * vocabulary rather than of the schema.
  */
opaque type SnapshotId <: Long = Long
object SnapshotId {
  def apply(value: Long): SnapshotId         = value
  extension (id: SnapshotId) def value: Long = id
}

opaque type DocumentId <: Long = Long
object DocumentId {
  def apply(value: Long): DocumentId         = value
  extension (id: DocumentId) def value: Long = id
}

/** A stored source text (ADR 0033): one per repository and content, shared by every
  * document of that repository with that content.
  */
opaque type SourceTextId <: Long = Long
object SourceTextId {
  def apply(value: Long): SourceTextId         = value
  extension (id: SourceTextId) def value: Long = id
}

opaque type SymbolId <: Long = Long
object SymbolId {
  def apply(value: Long): SymbolId         = value
  extension (id: SymbolId) def value: Long = id
}

opaque type PackageId <: Long = Long
object PackageId {
  def apply(value: Long): PackageId         = value
  extension (id: PackageId) def value: Long = id
}

/** The job queue's own two ids (spec §4, §6): an upload and the job it becomes once
  * `finalizeIndexUpload` has checked it. `UploadId` is a `UUID`, not a `bigint` — it is
  * handed to CI and back, and a guessable sequential id would let one upload's caller
  * finalize another's.
  */
opaque type UploadId <: UUID = UUID
object UploadId {
  def apply(value: UUID): UploadId         = value
  extension (id: UploadId) def value: UUID = id
}

opaque type IngestJobId <: Long = Long
object IngestJobId {
  def apply(value: Long): IngestJobId         = value
  extension (id: IngestJobId) def value: Long = id
}

/** One claim of an artifact job by an indexer (ADR 0037). A `UUID` for the reason
  * `UploadId` is: it is handed to the indexer and back, and it is all that says the caller
  * is the one holding the job.
  */
opaque type ArtifactClaimId <: UUID = UUID
object ArtifactClaimId {
  def apply(value: UUID): ArtifactClaimId         = value
  extension (id: ArtifactClaimId) def value: UUID = id
}

/** GHE's own id for a repository (ADR 0023): the one here that Horizon does not mint. It
  * stays the same when a repository is renamed or moved to another owner, and a new
  * repository under an old name gets a new one, so it is what tells two repositories apart
  * where their names cannot. Its own type so that it is never passed where Horizon's
  * `RepoId` belongs: both are a repository's `bigint`.
  */
opaque type GheRepoId <: Long = Long
object GheRepoId {
  def apply(value: Long): GheRepoId         = value
  extension (id: GheRepoId) def value: Long = id
}

// Each is declared `<: Long` rather than fully abstract. The bound keeps the useful half
// of the opacity — a `Long` cannot be passed where an id is wanted, so the mistakes these
// types exist to prevent are still compile errors — while letting the compiler see that an
// id is not a tuple. Skunk's codec composition (`a *: b`) is a match type that cannot
// reduce over a fully abstract type, so without the bound every multi-column statement in
// `modules/ingest` fails to compile. `horizon.scip.SymbolKeys` makes the same trade for
// the same reason.
