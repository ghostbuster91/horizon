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

/** `scip-java` and its version — spec §3 stores both, and `(repo, commit_sha, tool_name)`
  * is the idempotency key of spec §4, so the name is load-bearing rather than decorative.
  */
final case class ToolInfo(name: String, version: String)
