package horizon.scip.index

/** A source range: **0-based lines, 0-based characters, end-exclusive** (notes §6).
  *
  * The wire format has four spellings of this — our fork's `SingleLineRange` and
  * `MultiLineRange`, and upstream's packed `[sl, sc, ec]` / `[sl, sc, el, ec]` — and this
  * is the one shape the rest of Horizon sees. Normalizing to always-explicit `endLine`
  * costs one int and removes the "is this the three- or four-element form" question from
  * every call site that ever renders or compares a range.
  *
  * `character` is a **UTF-16 code unit** offset. scip-java never writes
  * `position_encoding` and counts as javac does, in UTF-16 by convention only, so for its
  * indexes the unit is formally unspecified and non-BMP source is a known mis-highlighting
  * hazard (notes §6, spec §7). An indexer that does name its unit, as scip-go names UTF-8
  * bytes, has its columns converted by the reader ([[Utf16Columns]]).
  */
final case class ScipRange(
    startLine: Int,
    startCharacter: Int,
    endLine: Int,
    endCharacter: Int
) {
  def isSingleLine: Boolean = startLine == endLine
}
