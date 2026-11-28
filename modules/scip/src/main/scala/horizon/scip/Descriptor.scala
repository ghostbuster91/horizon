package horizon.scip

/** One element of the descriptor suffix of a SCIP symbol — the part after the package
  * coordinates (notes §9).
  *
  * `disambiguator` is only ever set for [[Descriptor.Kind.Method]], and it carries its
  * own parentheses: `"()"`, `"(+1)"`, `"(+2)"`. Keeping it as opaque text rather than a
  * parsed ordinal is deliberate: the disambiguator is positional and declaration-order
  * dependent (notes §12), so it is a tie-breaker and not a signature. Anything that
  * reads meaning into the number is reading something the indexer never wrote down.
  */
final case class Descriptor(kind: Descriptor.Kind, name: String, disambiguator: String = "") {

  /** Canonical SCIP encoding, mirroring `ScipSymbols.Descriptor.encode`. */
  def encode: String = kind match {
    case Descriptor.Kind.Term          => Descriptor.encodeName(name) + "."
    case Descriptor.Kind.Method        => Descriptor.encodeName(name) + disambiguator + "."
    case Descriptor.Kind.Type          => Descriptor.encodeName(name) + "#"
    case Descriptor.Kind.Package       => Descriptor.encodeName(name) + "/"
    case Descriptor.Kind.Parameter     => "(" + Descriptor.encodeName(name) + ")"
    case Descriptor.Kind.TypeParameter => "[" + Descriptor.encodeName(name) + "]"
  }
}

object Descriptor {

  enum Kind {
    case Term, Method, Type, Package, Parameter, TypeParameter
  }

  /** Parses a full descriptor suffix, outermost first.
    *
    * `"com/example/Foo#bar(+1)."` yields
    * `[Package(com), Package(example), Type(Foo), Method(bar, "(+1)")]`.
    *
    * The grammar is only parseable **right to left** — a descriptor is identified by its
    * trailing sigil, not a leading one — so this walks backwards and prepends, mirroring
    * `SymbolDescriptor.Parser` in scip-java. Keeping that shape, rather than reaching for
    * a regex, is what makes backtick-quoted names and the `.` / `().` ambiguity between
    * terms and methods fall out correctly.
    */
  def parseAll(descriptors: String): Either[ScipSymbolError, List[Descriptor]] =
    try Right(Parser(descriptors).parseAll())
    catch case f: Parser.Failure => Left(ScipSymbolError.MalformedDescriptor(descriptors, f.at))

  /** Wraps a name in backticks when it is not a plain Java identifier, per
    * `ScipSymbols.Descriptor.encodeName`.
    */
  private[scip] def encodeName(name: String): String =
    if name.isEmpty then "``"
    else {
      val plain =
        Character.isJavaIdentifierStart(name.charAt(0)) &&
          (1 until name.length).forall(k => Character.isJavaIdentifierPart(name.charAt(k)))
      if plain then name else s"`$name`"
    }

  /** A port of scip-java's `SymbolDescriptor.Parser`, extended to peel every descriptor
    * rather than stopping at the innermost one.
    *
    * It keeps the original's mutable, index-walking style on purpose. This parser decides
    * which symbols Horizon can ingest at all, so it has to accept exactly what the
    * indexer emits, and a line-by-line correspondence with the Java is what keeps that
    * claim checkable when the indexer is upgraded.
    */
  private final class Parser(s: String) {
    import Parser.{BOF, EOF, Failure}

    private var i: Int    = s.length
    private var cur: Char = EOF

    def parseAll(): List[Descriptor] = {
      if s.isEmpty then throw Failure(0)
      advance()
      var acc = List.empty[Descriptor]
      var go  = true
      while go do {
        acc = parseDescriptor() :: acc
        if i < 0 then go = false
      }
      acc
    }

    private def fail(): Nothing = throw Failure(i)

    private def advance(): Unit = {
      val _ = readChar()
    }

    private def readChar(): Char = {
      if i < 0 then fail()
      if i == 0 then {
        i = -1
        cur = BOF
      } else {
        i -= 1
        cur = s.charAt(i)
      }
      cur
    }

    private def parseValue(): String =
      if cur == '`' then {
        val end = i
        while readChar() != '`' do ()
        advance()
        s.substring(i + 2, end)
      } else {
        val end = i + 1
        if !Character.isJavaIdentifierPart(cur) then fail()
        while Character.isJavaIdentifierPart(readChar()) && cur != BOF do ()
        s.substring(i + 1, end)
      }

    /** Returns the disambiguator *including* its parentheses: `"()"`, `"(+1)"`. */
    private def parseDisambiguator(): String = {
      val end = i + 1
      if cur != ')' then fail()
      while readChar() != '(' do ()
      advance()
      s.substring(i + 1, end)
    }

    private def parseDescriptor(): Descriptor = cur match {
      case '.' =>
        advance()
        if cur == ')' then {
          val disambiguator = parseDisambiguator()
          Descriptor(Kind.Method, parseValue(), disambiguator)
        } else Descriptor(Kind.Term, parseValue())
      case '#' =>
        advance()
        Descriptor(Kind.Type, parseValue())
      case '/' =>
        advance()
        Descriptor(Kind.Package, parseValue())
      case ')' =>
        advance()
        val value = parseValue()
        if cur != '(' then fail()
        advance()
        Descriptor(Kind.Parameter, value)
      case ']' =>
        advance()
        val value = parseValue()
        if cur != '[' then fail()
        advance()
        Descriptor(Kind.TypeParameter, value)
      case _ => fail()
    }
  }

  private object Parser {

    /** What `readChar` reports once it steps off the front of the string. It has to be a
      * distinct sentinel rather than just `i < 0`, because `Character.isJavaIdentifierPart`
      * answers *true* for NUL — identifier-ignorable control characters count — and the
      * name loop would otherwise run straight past the start of the string.
      */
    private[Descriptor] val BOF: Char = 0x00.toChar
    private[Descriptor] val EOF: Char = 0x1a.toChar

    /** Stackless: a malformed descriptor is an expected outcome on real indexes, not an
      * exceptional one, and collecting a stack trace per bad symbol would dominate ingest.
      */
    private[Descriptor] final class Failure(val at: Int)
        extends RuntimeException(null, null, false, false)
  }
}
