package horizon.scip.index

/** One indexed source file, as it appears on the wire.
  *
  * This is the unit the reader hands out and the unit ingest processes: a `document` row,
  * its `definition` rows, its `symbol_document` postings and one occurrence blob
  * (spec §3, §4). Peak memory is therefore one of these at a time — ~3 KB on average and
  * 13 KB at the worst in a real index, against an aggregated index that can run to
  * hundreds of megabytes (notes §10).
  *
  * Fields the wire has and this type does not, dropped once here rather than everywhere
  * downstream: `Occurrence.syntax_kind`, `Occurrence.diagnostics` and
  * `Occurrence.override_documentation`. None of them is ever written by our indexer
  * (notes §3), so carrying them would be carrying always-empty fields that imply a
  * capability — syntax highlighting, diagnostics — that Horizon does not have (spec §6).
  * (scip-go writes `diagnostics`, only to mark a deprecated symbol.) Dropping them here is
  * safe because nothing re-serializes a [[ScipDocument]]: [[ScipTextFill]], which does
  * write indexes, works on the wire messages instead.
  *
  * `position_encoding` is not carried either, but it is not dropped: the reader converts
  * every column to UTF-16 by it ([[Utf16Columns]]), so the unit is always the same.
  */
final case class ScipDocument(
    relativePath: String,
    /** Written as a free-form string (`"java"`, `"kotlin"`, `"scala"`), not the `Language`
      * enum (notes §15). Stored as given; Horizon has no reason to validate it.
      */
    language: Option[String],
    occurrences: Vector[ScipOccurrence],
    /** `SymbolInformation` for symbols *defined here* — and for this document's
      * `local N`s, which must never reach a global table (notes §7, spec §2).
      */
    symbols: Vector[SymbolInformation],
    /** Source text. Indexers embed it only partially (notes §4); `horizon upload` fills
      * in the rest from the CI checkout with [[ScipTextFill]] (ADR 0014), so an index
      * that came through the CLI has it for every file that was on disk.
      *
      * Ingest stores it as the document's source object, and computes `git_blob_sha` and
      * `line_count` from it.
      *
      * An empty string is indistinguishable from an absent one in proto3, so an empty
      * source file reads as [[None]], the same as a file whose text is missing.
      */
    text: Option[String],
    /** Ranges the reader decoded but that describe no text, and could not read as
      * anything that does (notes §6). Each one cost this document an occurrence, or an
      * occurrence its enclosing range; ingest records them as one `malformed_range`
      * snapshot warning and a `rejected_range` row apiece (ADR 0031).
      */
    rejected: Vector[RejectedRange] = Vector.empty
)

object ScipDocument {

  /** Collapses `./`, doubled slashes, backslashes and resolvable `..` segments out of a
    * document's reported relative path, so the same file reported two different ways by
    * two indexer runs — or matched against git's tracked paths in `horizon upload` —
    * becomes one canonical path rather than two.
    *
    * Deliberately conservative: a leading `..` that would escape the root is kept rather
    * than dropped, because guessing what it should resolve to is worse than letting
    * downstream checks see the oddity.
    */
  def normalizePath(path: String): String =
    path
      .replace('\\', '/')
      .split('/')
      .toVector
      .foldLeft(Vector.empty[String]) { (acc, segment) =>
        segment match {
          case "" | "."                                 => acc
          case ".." if acc.nonEmpty && acc.last != ".." => acc.init
          case other                                    => acc :+ other
        }
      }
      .mkString("/")
}

/** A range left out of a [[ScipDocument]] because it describes no text: a negative
  * position, or an end before its own start.
  *
  * Not every such range ends up here. scalac's backwards span for a right-associative call
  * is read as the operator it selects (notes §6), so what is left is what Horizon has no
  * explanation for — which is why it is kept, in `rejected_range`, rather than only
  * counted, and why it is a warning rather than [[ScipIndexError.UnreadableRange]].
  */
final case class RejectedRange(
    /** The occurrence's position in the wire document's occurrence list. */
    occurrenceIndex: Int,
    symbol: String,
    range: ScipRange,
    /** `true` when it was the occurrence's enclosing range: the occurrence itself was
      * kept, without one. `false` when the occurrence was dropped.
      */
    enclosing: Boolean
) {
  def describe: String = {
    val r    = range
    val span = s"${r.startLine}:${r.startCharacter}-${r.endLine}:${r.endCharacter}"
    if enclosing then s"enclosing range $span of `$symbol` (occurrence kept without it)"
    else s"`$symbol` at $span (occurrence dropped)"
  }
}

/** One symbol reference at one position.
  *
  * Occurrences are the bulk of an index — tens of millions of rows for a large snapshot
  * if stored naively, which is why spec §3 splits them into coarse Postgres postings plus
  * a per-document blob.
  */
final case class ScipOccurrence(
    range: ScipRange,
    symbol: String,
    /** The raw `symbol_roles` bitset.
      *
      * Our indexer writes only `Definition` (1) or `0` — no import marking, no read/write
      * distinction, no test tagging (notes §5) — so [[isDefinition]] is the whole of the
      * information in practice. The raw value is still carried so that an indexer that
      * starts writing more becomes *visible* rather than silently flattened.
      */
    symbolRoles: Int,
    /** The range of the construct the occurrence belongs to, when the indexer emitted one
      * (a definition's whole body, typically). Absent on most references.
      */
    enclosingRange: Option[ScipRange]
) {

  /** `roles & 1` — see [[symbolRoles]]. */
  def isDefinition: Boolean = (symbolRoles & ScipOccurrence.DefinitionRole) != 0
}

object ScipOccurrence {

  /** `SymbolRole.Definition`. The only bit our indexer sets (notes §5). */
  val DefinitionRole: Int = 1
}

/** What the indexer knows about a symbol it defined (notes §14).
  *
  * For a cross-repo reference this is the *only* source of metadata that will ever exist:
  * `Index.external_symbols` is not ingested (and is empty for Java sources), so the
  * consumer's index records the symbol string and nothing else (notes §2). Joining these rows across repositories is
  * the product (spec §1).
  */
final case class SymbolInformation(
    symbol: String,
    /** The **numeric** `SymbolInformation.Kind`.
      *
      * Kept as an int all the way into the database (spec §3, `kind_num`). The enum has
      * ~105 sparse values with aliases, so mapping by name or ordinal is a trap
      * (notes §14) — and an unknown number from a newer indexer must survive ingest
      * rather than fail it.
      */
    kindNum: Int,
    displayName: Option[String],
    /** Javadoc/kdoc, when the source had any. */
    documentation: Vector[String],
    /** `signature_documentation.text` — a rendered declaration such as
      * `private static String staticOverload(String value)`.
      *
      * The wire message also carries a language and an occurrence list; the occurrences
      * are never set (notes §14), and the language is the document's own, so only the
      * text is kept.
      */
    signature: Option[String],
    /** Populated **only for `local N` symbols** (notes §13), which is what makes it the
      * cheapest available test for "is this symbol document-scoped" short of parsing the
      * symbol string.
      */
    enclosingSymbol: Option[String],
    relationships: Vector[Relationship]
)

/** An edge to another symbol: supertypes, overrides, and the aggregator's synthesized
  * inverse edges (notes §13).
  *
  * The four flags are stored packed into a `symbol_relationship` row (spec §3). They are
  * not mutually exclusive — an override is `is_implementation` *and* `is_reference` — so
  * they stay four booleans rather than becoming an enum.
  */
final case class Relationship(
    symbol: String,
    isReference: Boolean,
    isImplementation: Boolean,
    isTypeDefinition: Boolean,
    isDefinition: Boolean
)
