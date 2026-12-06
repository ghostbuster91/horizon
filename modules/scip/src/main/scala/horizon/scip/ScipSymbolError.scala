package horizon.scip

/** Why a symbol string could not be read.
  *
  * Parsing returns these rather than throwing because a malformed symbol must cost
  * that one symbol and nothing more. scip-java takes the same position in
  * `SymbolDescriptor.toplevel` ("one malformed symbol out of a compiler plugin should
  * cost that symbol its package rather than the whole index"), and an ingest that
  * aborts a whole snapshot over one bad string would be strictly worse: the snapshot
  * never reaches `ready`, so the repository silently loses all navigation.
  */
enum ScipSymbolError {
  case Empty
  case MalformedLocal(text: String)
  case MissingField(text: String, field: String)

  /** A coordinate field is present — there is a space on each side of it — but empty: two
    * adjacent delimiters with nothing between them. Distinct from [[MissingField]], which
    * is the field never starting at all: a package name or version can legitimately be
    * [[ResolvedDependencys.SentinelName]], but never the empty string, and letting it
    * through would put an unjoinable, undisplayable row in the `package` table.
    */
  case EmptyField(text: String, field: String)
  case UnterminatedQuote(text: String, at: Int)
  case EmptyDescriptors(text: String)
  case MalformedDescriptor(descriptors: String, at: Int)

  def message: String = this match {
    case Empty                       => "empty symbol string"
    case MalformedLocal(text)        => s"expected `local <n>`, got: $text"
    case MissingField(text, field)   => s"symbol ends before its $field field: $text"
    case EmptyField(text, field)     => s"symbol's $field field is empty: $text"
    case UnterminatedQuote(text, at) => s"unterminated backtick quote at $at: $text"
    case EmptyDescriptors(text)      => s"symbol has package coordinates but no descriptors: $text"
    case MalformedDescriptor(d, at)  => s"invalid descriptor:\n$d\n${" " * at.max(0)}^"
  }
}
