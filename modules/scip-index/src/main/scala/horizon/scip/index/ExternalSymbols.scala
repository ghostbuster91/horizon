package horizon.scip.index

/** One entry of `Index.external_symbols`, as far as Horizon reads it: the symbol and its
  * relationships (ADR 0045).
  *
  * An external symbol is one the index references and does not define. Its relationships
  * are what only the referencing build can know, such as scip-go's "this dependency's type
  * implements my interface" (notes §17): the dependency's own index never names that
  * interface. The rest of the entry (kind, display name, signature) describes someone
  * else's symbol as the referencing build saw it, and is not read, so that nothing here
  * can reach the `symbol` rows other repositories share.
  */
final case class ExternalSymbol(symbol: String, relationships: Vector[Relationship])

/** What the reader kept of an index's `external_symbols`.
  *
  * Only entries with relationships are kept, and only up to
  * [[ExternalSymbols.MaxRelationships]] relationships in all: the entries arrive outside the
  * document stream and are held until it ends, so the memory they take has to be bounded by
  * something other than the index. What is over the bound is counted in [[dropped]], and
  * ingest records it as a warning.
  *
  * @param seen
  *   every entry the index had, kept or not
  * @param relationshipCount
  *   the relationships [[kept]] holds, which is what the bound is on
  */
final case class ExternalSymbols(
    kept: Vector[ExternalSymbol],
    seen: Int,
    dropped: Int,
    relationshipCount: Int
) {

  /** `entry` added: kept if it has relationships and they fit, counted either way. */
  def add(entry: ExternalSymbol): ExternalSymbols =
    if entry.relationships.isEmpty then copy(seen = seen + 1)
    else if relationshipCount + entry.relationships.size > ExternalSymbols.MaxRelationships then
      copy(seen = seen + 1, dropped = dropped + 1)
    else
      copy(
        kept = kept :+ entry,
        seen = seen + 1,
        relationshipCount = relationshipCount + entry.relationships.size
      )
}

object ExternalSymbols {

  val empty: ExternalSymbols = ExternalSymbols(Vector.empty, 0, 0, 0)

  /** The most relationships kept from one index's external symbols. A real index has far
    * fewer: sbt's 4,906 external symbols (notes §2) carry a few each, scip-go's one per
    * interface a dependency's type satisfies.
    */
  val MaxRelationships: Int = 200_000
}
