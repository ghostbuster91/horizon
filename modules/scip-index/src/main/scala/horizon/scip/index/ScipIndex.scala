package horizon.scip.index

/** A whole index, in memory. See [[ScipIndexReader.readAll]] for why that is a test
  * convenience rather than the ingest path.
  */
final case class ScipIndex(
    metadata: ScipMetadata,
    documents: Vector[ScipDocument],
    externalSymbolCount: Int
)
