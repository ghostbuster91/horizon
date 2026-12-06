package horizon.objects

import java.util.UUID

/** How long a raw uploaded `index.scip` is kept.
  *
  * Spec §7 keeps the upload for a `release` snapshot indefinitely — it is what makes
  * promoting a release to full data later possible without re-running CI on an old tag —
  * and a branch-head upload for 30 days, for reingest and debugging.
  *
  * This is a property of the *key*, not of a database row, because that is the only way a
  * bucket lifecycle rule can tell the two apart: a rule selects by prefix, so the two
  * retentions have to live under different prefixes. Encoding it in the path means the
  * expiry keeps working even if the matching `index_upload` row is gone.
  */
enum RawUploadRetention(val segment: String) {

  /** Deleted by the bucket's lifecycle rule after [[S3Config.rawUploadRetentionDays]]. */
  case Expiring extends RawUploadRetention("expiring")

  /** Never expired by a rule. Dropped, if ever, by release GC (spec §7). */
  case Permanent extends RawUploadRetention("permanent")
}

/** The bucket's layout.
  *
  * One place, because two things have to agree about it and neither fails loudly when they
  * do not: the lifecycle rule selects raw uploads by prefix, and retention deletes a
  * snapshot's blobs by prefix. A rule whose prefix no longer matches the keys does not
  * error — it just never fires, and the bucket grows forever.
  */
object ObjectKeys {

  /** Everything a snapshot owns, so retention is one prefix delete per snapshot. */
  val Snapshots: String = "snapshots/"

  val RawUploads: String = "uploads/"

  /** The prefix a lifecycle rule expires. */
  def rawUploadPrefix(retention: RawUploadRetention): String =
    s"$RawUploads${retention.segment}/"

  /** Keyed by upload id rather than by commit, because the upload exists before anyone has
    * parsed the index and so before the snapshot it will become is known (§6).
    */
  def rawUpload(retention: RawUploadRetention, uploadId: UUID): String =
    s"${rawUploadPrefix(retention)}$uploadId/index.scip"

  /** Everything written for one snapshot. */
  def snapshotPrefix(snapshotId: Long): String =
    s"$Snapshots$snapshotId/"

  /** One document's occurrence blob (spec §3, tier 2).
    *
    * The repo-relative path goes into the key as-is, so a blob can be found from a
    * `document` row without a lookup, and so that a listing of the prefix reads like the
    * repository.
    */
  def occurrenceBlob(snapshotId: Long, relativePath: String): String =
    s"${snapshotPrefix(snapshotId)}occurrences/$relativePath.hzob"

  /** Everything stored for a repository rather than for one of its snapshots. */
  val Repos: String = "repos/"

  /** A source text, a zstd frame (ADR 0014), stored once per repository and content (ADR
    * 0033): every document of the repository whose text has this git blob id points at
    * it, from whichever snapshot. Not under a snapshot's prefix, so a snapshot's prefix
    * delete leaves it; `SnapshotGc` deletes it once its `source_text` row names it no more.
    *
    * `generation` distinguishes one `source_text` row's lifecycle from a later row for the
    * same `(repoId, gitBlobSha)`: after GC deletes an unused row and before it deletes that
    * row's object, a concurrent ingest claiming the same text inserts a new row with a
    * fresh generation, so GC's delayed object delete can never remove the newly written
    * object.
    *
    * Snapshots ingested before ADR 0033 have theirs at `snapshots/<id>/sources/<path>.zst`,
    * which their prefix delete still removes.
    */
  def sourceText(repoId: Long, gitBlobSha: String, generation: UUID): String =
    s"$Repos$repoId/sources/$gitBlobSha/$generation.zst"
}
