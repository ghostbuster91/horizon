package horizon.occurrence

import scala.annotation.tailrec

import horizon.scip.ScipSymbol
import horizon.scip.index.{ScipDocument, ScipOccurrence, SymbolInformation}

/** What a document's occurrence blob holds: every occurrence, and the metadata for the
  * symbols that exist **only** in this file.
  *
  * The second part is easy to miss and not optional. `local N` is document-scoped
  * (notes §7), so locals never enter the global `symbol` table — spec §2 says outright
  * that they "exist only inside the document's occurrence blob". If their display names,
  * kinds and signatures were not here, hovering a local variable would show nothing at
  * all, because there is nowhere else for that metadata to live.
  *
  * Occurrences are held in **canonical positional order**, sorted by range and then by
  * symbol. That is not the order the index listed them in (though scip-java happens to
  * emit them sorted already — measured: zero out of order across the test index), and
  * nothing may depend on the original order: occurrences are a set, the order is what
  * makes the line numbers delta-encodable, and sorting is what makes [[inLines]] a slice
  * rather than a scan.
  */
final case class OccurrenceBlobContents(
    occurrences: Vector[ScipOccurrence],
    localSymbols: Vector[SymbolInformation]
) {

  /** The running max of `range.endLine` up to and including each index. Monotonic by
    * construction, which is what lets [[firstOverlapping]] binary-search it: an
    * occurrence sorted earlier can still *end* later than one sorted after it (a class
    * spanning 500 lines, sorted by its opening brace, ends after every occurrence inside
    * it), so the lower bound of an overlap query cannot be found from `startLine` alone.
    */
  private val maxEndLineSoFar: Vector[Int] =
    occurrences
      .scanLeft(Int.MinValue)((max, occurrence) => math.max(max, occurrence.range.endLine))
      .tail

  /** The occurrences that overlap a line range, for the viewport-scoped
    * `Document.occurrences(startLine, endLine)` of spec §6.
    *
    * `endLine` is inclusive, matching the GraphQL field: a viewport is a pair of visible
    * lines, not a half-open interval. "Overlap" rather than "start within": a multi-line
    * occurrence (a class, a method) that opens above the viewport but is still visible in
    * it must not be dropped just because its start line is out of range.
    */
  def inLines(startLine: Int, endLine: Int): Vector[ScipOccurrence] =
    // Two binary searches rather than a filter: a 5000-line file's full occurrence list
    // is exactly what §6 says must not be touched to paint one screen of it. The lower
    // bound is the first index whose running max end-line reaches into the viewport; the
    // upper bound is the usual "starts after the viewport" cutoff. The window between
    // them is a superset of the true overlap set, so one filter narrows it the rest of
    // the way — still bounded by the window's size, not the whole document's.
    occurrences
      .slice(firstOverlapping(startLine, 0, occurrences.size), occurrences.size)
      .takeWhile(_.range.startLine <= endLine)
      .filter(_.range.endLine >= startLine)

  @tailrec
  private def firstOverlapping(startLine: Int, low: Int, high: Int): Int =
    if (low >= high) low
    else {
      val middle = (low + high) >>> 1
      if (maxEndLineSoFar(middle) < startLine) firstOverlapping(startLine, middle + 1, high)
      else firstOverlapping(startLine, low, middle)
    }
}

object OccurrenceBlobContents {

  /** Splits a document the way spec §3 stores it: all occurrences into the blob, local
    * symbol metadata into the blob, global symbol metadata into Postgres.
    */
  def of(document: ScipDocument): OccurrenceBlobContents =
    OccurrenceBlobContents(
      occurrences = canonical(document.occurrences),
      // Sorted for the same reason occurrences are: `document.symbols` is indexer
      // iteration order, which is not pinned by anything, and a document's blob must not
      // depend on it.
      localSymbols = document.symbols.filter(symbol => isLocal(symbol.symbol)).sortBy(_.symbol)
    )

  /** The sort [[OccurrenceBlobContents]] documents. Deterministic to the last tie: two
    * occurrences can share a range — a class and its synthesized constructor do — and an
    * unstable order there would make the encoding of one document differ between runs.
    */
  def canonical(occurrences: Vector[ScipOccurrence]): Vector[ScipOccurrence] =
    occurrences.sortBy { occurrence =>
      val range = occurrence.range
      (range.startLine, range.startCharacter, range.endLine, range.endCharacter, occurrence.symbol)
    }

  /** Anything that parses as `local N`. A symbol we cannot parse is treated as global,
    * which is the safe direction: it lands in Postgres where it is visible, rather than
    * being buried in a blob that only this file can see.
    */
  def isLocal(symbol: String): Boolean =
    ScipSymbol.parse(symbol) match {
      case Right(_: ScipSymbol.Local) => true
      case _                          => false
    }
}
