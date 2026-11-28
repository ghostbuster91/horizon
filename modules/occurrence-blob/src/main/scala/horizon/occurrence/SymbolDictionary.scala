package horizon.occurrence

import horizon.scip.index.SymbolInformation

/** The per-document symbol dictionary — the whole reason this format exists.
  *
  * SCIP interns nothing: every occurrence repeats the full qualified symbol string, and
  * index size is dominated by that text (notes §10). Within one document the same handful
  * of symbols recurs constantly, so replacing each with a small integer is the single
  * biggest storage win available (spec §3), and it is load-bearing for cost rather than a
  * micro-optimization. Measured on the test index: the distinct symbols of a document are
  * 42.5% fewer bytes than the occurrence list's repeated strings, before compression.
  *
  * Ids are assigned by **descending frequency**, ties broken lexicographically. Two
  * reasons: the hottest symbols then get one-byte varints, and the tie-break makes the
  * dictionary — and therefore the whole blob — a deterministic function of the document,
  * so re-ingesting an unchanged file produces identical bytes.
  */
private[occurrence] final class SymbolDictionary private (val symbols: Vector[String]) {

  private val refs: Map[String, Int] = symbols.iterator.zipWithIndex.toMap

  def size: Int = symbols.size

  def ref(symbol: String): Int =
    refs.getOrElse(symbol, throw IllegalStateException(s"symbol missing from dictionary: $symbol"))

  def symbolAt(ref: Int): Either[OccurrenceBlobError, String] =
    if ref >= 0 && ref < symbols.size then Right(symbols(ref))
    else Left(OccurrenceBlobError.Malformed(s"symbol ref $ref outside dictionary of $size"))
}

private[occurrence] object SymbolDictionary {

  def of(symbols: Vector[String]): SymbolDictionary = SymbolDictionary(symbols)

  /** Every symbol string the blob will mention, frequency-ordered.
    *
    * Not only the occurrences': a local's own symbol, its `enclosing_symbol`, and the
    * targets of its relationships are all symbol strings that must survive the round trip,
    * and a relationship target is very often a *global* symbol (`java/lang/Object#`), so
    * the dictionary is not just "the locals and the referenced globals of this file".
    */
  def build(contents: OccurrenceBlobContents): SymbolDictionary = {
    val counts = scala.collection.mutable.LinkedHashMap.empty[String, Int]

    def seen(symbol: String): Unit = {
      val _ = counts.updateWith(symbol)(previous => Some(previous.getOrElse(0) + 1))
    }

    contents.occurrences.foreach(occurrence => seen(occurrence.symbol))
    contents.localSymbols.foreach { local =>
      seen(local.symbol)
      local.enclosingSymbol.foreach(seen)
      local.relationships.foreach(relationship => seen(relationship.symbol))
    }

    SymbolDictionary(
      counts.toVector.sortBy((symbol, count) => (-count, symbol)).map((symbol, _) => symbol)
    )
  }

  /** Which of a document's symbols belong to the blob at all. Exposed for the encoder's
    * sanity check; see [[OccurrenceBlobContents.of]] for the split itself.
    */
  def isCarried(symbol: SymbolInformation): Boolean = OccurrenceBlobContents.isLocal(symbol.symbol)
}
