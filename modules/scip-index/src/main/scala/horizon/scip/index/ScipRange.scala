package horizon.scip.index

/** A source range: **0-based lines, 0-based characters, end-exclusive** (notes §6).
  *
  * The wire format has four spellings of this — our fork's `SingleLineRange` and
  * `MultiLineRange`, and upstream's packed `[sl, sc, ec]` / `[sl, sc, el, ec]` — and this
  * is the one shape the rest of Horizon sees. Normalizing to always-explicit `endLine`
  * costs one int and removes the "is this the three- or four-element form" question from
  * every call site that ever renders or compares a range.
  *
  * `character` is a **UTF-16 code unit** offset by javac convention only:
  * `position_encoding` is never written, so the encoding is formally unspecified and
  * non-BMP source is a known mis-highlighting hazard (notes §6, spec §7). The reader does
  * not try to fix that — it cannot, the information isn't on the wire.
  */
final case class ScipRange(
    startLine: Int,
    startCharacter: Int,
    endLine: Int,
    endCharacter: Int
) {
  def isSingleLine: Boolean = startLine == endLine
}
