package horizon.scip.index

/** Why an `index.scip` could not be read.
  *
  * These are **snapshot-level** failures, and that is the difference between this enum
  * and [[horizon.scip.ScipSymbolError]]. A single malformed symbol string costs that one
  * symbol its package; a malformed index means we cannot say what the file contains at
  * all, and spec §4 is explicit that ingest should then fail loudly rather than flip a
  * half-read snapshot to `ready`.
  *
  * Note what is deliberately *not* here: `java.io.IOException`. A connection dropping
  * mid-download is a transport problem and retrying the job may well succeed, so it
  * propagates as the exception it is. Everything in this enum is a property of the bytes
  * themselves — retrying that fetches the same bad bytes again.
  */
enum ScipIndexError {

  /** The stream ended, or protobuf rejected the bytes, before a message was complete.
    *
    * Truncation lands here too: protobuf reports an input that "ended unexpectedly" as an
    * ordinary parse failure, and an upload cut short by a dead CI runner is exactly that.
    */
  case Malformed(detail: String)

  /** The stream carries documents but no leading `Metadata` — so it is a per-file shard,
    * not an aggregated index (notes §15).
    *
    * The absence of `project_root` is how scip-java's own tooling tells the two apart,
    * and it is a plausible mistake for a CI job to make: the shards are sitting right
    * there under `META-INF/scip/`. Without `project_root` we cannot turn
    * `Document.relative_path` into a repo-relative path (spec §4), and shard symbols are
    * bare unqualified descriptors, so the cross-repo join would be wrong rather than
    * merely incomplete. Name the mistake instead of ingesting it.
    */
  case NotAnAggregatedIndex

  /** The stream held no top-level messages at all. */
  case EmptyIndex

  /** A second `Metadata` message — so this is two indexes concatenated, not one.
    *
    * A multi-module build is aggregated by passing several `--targetroot`s to **one**
    * `aggregate` run (notes §15), which is why Horizon models one index per commit
    * (spec §Decisions). Two metadata messages therefore mean two separate aggregate runs
    * stuck together, and their `project_root`s differ — so ignoring the second would
    * attribute its documents to the first snapshot and resolve their paths against the
    * wrong repository root. Silently wrong contents is worth failing an ingest for.
    *
    * Several indexes of one commit are merged by `horizon upload`, which is given each
    * and knows where each is rooted ([[ScipIndexMerge]], ADR 0049); what it sends has one
    * metadata.
    */
  case MultipleMetadata

  /** A `Document` arrived with an empty `relative_path`.
    *
    * It is the document's identity — `UNIQUE(snapshot_id, relative_path)` in spec §3, and
    * the key [[ScipTextFill]] finds its contents by in the CI checkout (ADR 0014).
    */
  case DocumentWithoutPath

  /** An occurrence whose range we could not decode.
    *
    * Our indexer always writes one of the two typed `oneof`s, and both `ScipRange.from`
    * and the aggregator **throw** on an untyped occurrence (notes §6); this reader also
    * accepts upstream's packed form. So reaching this case means a third encoding we have
    * never seen, or corruption. Dropping the occurrence would silently cost navigation at
    * that position, which is indistinguishable to a user from Horizon being wrong — fail
    * the snapshot and let the error name the position.
    *
    * A range that decodes but describes no text (negative, or ending before it starts) is
    * not this case: it is read as scalac's right-associative select span where it is one,
    * and is otherwise a [[RejectedRange]], recorded rather than fatal (ADR 0031).
    */
  case UnreadableRange(path: String, occurrenceIndex: Int, symbol: String, detail: String)

  /** A `Metadata` message arrived, but a field it must carry is empty.
    *
    * An empty `project_root` is indistinguishable, at the point `relative_path` gets
    * normalized against it (notes §4), from one that was never set; an empty tool name
    * says nothing of what made the index, which is all a snapshot records of it (ADR
    * 0049). Either way the index parses but names nothing usable.
    */
  case EmptyMetadata(field: String)

  def message: String = this match {
    case Malformed(detail)    => s"malformed SCIP index: $detail"
    case NotAnAggregatedIndex =>
      "index.scip has documents but no Metadata — this looks like a per-file shard " +
        "(notes §15), not the output of `scip-java aggregate`"
    case EmptyIndex       => "index.scip contains no messages"
    case MultipleMetadata =>
      "index.scip carries a second Metadata message — two aggregated indexes appear to " +
        "have been concatenated; give each to `horizon upload` as an `--index` of its own"
    case DocumentWithoutPath                        => "document has an empty relative_path"
    case UnreadableRange(path, idx, symbol, detail) =>
      s"$path: occurrence $idx of `$symbol` has no readable range ($detail)"
    case EmptyMetadata(field) => s"index.scip's Metadata has an empty $field"
  }
}
