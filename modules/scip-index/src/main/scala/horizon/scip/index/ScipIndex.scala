package horizon.scip.index

/** A whole index, in memory. See [[ScipIndexReader.readAll]] for why that is a test
  * convenience rather than the ingest path.
  */
final case class ScipIndex(
    metadata: ScipMetadata,
    documents: Vector[ScipDocument],
    externalSymbols: ExternalSymbols
) {

  /** Every `external_symbols` entry the index had, kept or not. */
  def externalSymbolCount: Int = externalSymbols.seen
}
