package horizon.scip.index

/** The leading metadata-only `Index` of an aggregated index (notes §1, §15).
  *
  * Becomes the `snapshot` row of spec §2.
  */
final case class ScipMetadata(
    /** `file:///abs/path` as the aggregator saw it — the build machine's path, not ours.
      *
      * Kept verbatim. `Document.relative_path` is relative to *this* root, so turning
      * stored paths into repo-relative ones is a normalization against the repo root
      * (spec §4) that needs to know where the repo was checked out. That is the ingest
      * worker's business, not the reader's, and a reader that silently guessed would make
      * the guess invisible.
      */
    projectRoot: String,
    tool: ToolInfo
)

/** `scip-java` and its version. A snapshot lists the tools of the indexes merged into
  * it (`snapshot_tool`, ADR 0049), and two indexes of one path are merged only when they
  * are one tool's. Nothing is keyed by a tool any more.
  */
final case class ToolInfo(name: String, version: String)
