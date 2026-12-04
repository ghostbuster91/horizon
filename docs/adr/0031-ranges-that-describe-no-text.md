# 0031: scalac's backwards ranges are decoded; any other range that describes no text is dropped and recorded

- **Status**: Accepted

## Context

`ScipIndexReader` rejected any occurrence whose range had a negative position or ended
before it started, as `ScipIndexError.UnreadableRange`, and that error failed the
document and with it the whole ingest job. The reasoning was that a dropped occurrence
silently costs navigation at one position, which a user cannot tell apart from Horizon
being wrong.

Scala 3 writes exactly such ranges, legitimately (scip-notes §6). For an infix call of a
right-associative operator such as scodec's `::`, `ExtractSemanticDB.selectSpan` ends the
range where the operator ends and starts it where the receiver starts, which is after the
end; scip-java's SemanticDB converter copies it as it is. Scala 3.9.0 and 3.10.0 behave
the same. So a Scala repository that writes `a :: b :: c` over scodec codecs was
unindexable: a real job stopped at 60 of 99 documents on two such occurrences in one file.

The range is not garbage. Its end is exact, and the operator's name is in the symbol,
so the operator's span can be read back. That was checked against compiler output, not
inferred: a probe compiled with Scala 3.9.0 at several indentations and with extra
whitespace around the operator put every decoded span exactly on its `::`.

## Decision

1. **scalac's backwards select span is decoded, not rejected.** A single-line range that
   ends before it starts, on a global symbol whose last descriptor names a
   right-associative operator (a name ending in `:`), becomes
   `[end - name.length, end)` on that line, when that start is not negative. The
   occurrence is kept with that range and nothing is recorded: it is a known encoding,
   not a loss.
2. **Any other range that describes no text** (a negative position, an end before its
   start that (1) does not explain) is left out of the `ScipDocument` and listed in
   `ScipDocument.rejected` as a `RejectedRange`. When it is an occurrence's own range, the
   occurrence is dropped; when it is the enclosing range, the occurrence is kept without
   one. Enclosing ranges are never decoded as in (1): they are a definition's extent,
   never a selection.
3. **What is dropped is recorded twice.** Each affected document gets one
   `malformed_range` snapshot warning, naming how many ranges it lost and the first few,
   which is what `Snapshot.warnings` shows. Every dropped range also gets a row in
   `rejected_range` (V11), as the wire had it: occurrence index, symbol string, whether it
   was the enclosing range, and the four coordinates. The rows are there so that what an
   indexer writes, and where, can be looked into after the index itself is gone; an API
   over them is future work.
4. **A range the reader cannot decode stays fatal** (`UnreadableRange`): no range at all,
   or a packed range of the wrong arity. Those mean an encoding Horizon has never seen, or
   corruption, not a known indexer quirk.

## Consequences

- Scala repositories that call scodec's `::` (and any operator scalac spans the same way)
  ingest without warnings, and the operator navigates like any other reference.
- Nothing downstream of the reader ever sees a range that describes no text: line slicers
  and viewport code may keep assuming `start <= end`.
- The decode trusts that a backwards single-line range on a right-associative name is
  scalac's select span. If some indexer wrote such a range for another reason, it would
  be read as the operator before its end rather than recorded. The guards (one line, a
  name ending in `:`, the name fitting before the end) keep that to the shape scalac
  produces.
- Another source of impossible ranges shows up as warnings and `rejected_range` rows, not
  as failed jobs. Their count is what to watch; a new kind that is legitimate gets a
  decode of its own, as (1) is, with the evidence in scip-notes.
- `rejected_range` is owned by its document and snapshot (`ON DELETE CASCADE`), so it
  leaves with the snapshot's GC and needs no retention rule of its own.
