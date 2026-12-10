package horizon.scip

/** A SCIP symbol string, split into its wire-level fields.
  *
  * Parsing keeps the **original slices** rather than re-encoded values. The full symbol
  * string is itself the cross-repo join key (spec §1): a reference emitted compiling
  * repo A and the definition emitted compiling repo B are the same string, byte for
  * byte. Routing that string through an encoder before hashing would make the join
  * depend on our encoder agreeing with the indexer's, which is a dependency the design
  * does not otherwise have and cannot cheaply verify.
  */
sealed trait ScipSymbol {

  /** The symbol exactly as it appeared in the index. */
  def text: String
}

object ScipSymbol {

  /** `local N` — numbered per `Document`, not globally (notes §7).
    *
    * Locals must never reach a global symbol table: the same string means different
    * things in different files. In Horizon they live only inside a document's
    * occurrence blob, which is why there is no way to derive a [[SymbolKeys.SymbolHash]]
    * from one.
    */
  final case class Local(text: String, id: Int) extends ScipSymbol

  /** A globally-scoped symbol: `<scheme> <manager> <package-name> <package-version> <descriptors>`.
    *
    * `scheme` and `manager` are retained but never interpreted. They are always
    * `scip-java` and `maven` from our indexer — `maven` even for the JDK (notes §9) — so
    * they discriminate nothing, and hard-coding them would be the one thing standing
    * between us and ingesting scip-go or scip-typescript later.
    */
  final case class Global(
      text: String,
      scheme: String,
      manager: String,
      packageName: String,
      packageVersion: String,
      descriptors: String
  ) extends ScipSymbol {

    def coordinates: PackageCoordinates =
      PackageCoordinates.classify(packageName, packageVersion)

    /** True when the indexer could not attribute this symbol to a package (notes §8), or
      * the package is one its repository's upload made local (`./<name>`, ADR 0053). Either
      * way the symbol is its repository's own, and nothing outside it names it.
      *
      * Keyed on the **name** alone, not on `name == "." && version == "."`. A symbol with
      * no package name is not globally joinable whatever its version says, and the
      * failure modes are asymmetric: treating a joinable symbol as repo-local loses a
      * link, whereas treating a repo-local symbol as joinable sends the user into another
      * team's service (spec §7, requirement 1). So the looser test is the safe one.
      */
    def isSentinelPackage: Boolean = PackageCoordinates.isLocal(packageName)

    /** A package with a name and no version: `scip-go gomod example.com/m . …`, which
      * scip-go writes for a module it cannot version (indexed outside git, or a dependency
      * whose version it cannot find). scip-java writes `.` for both fields or neither
      * (notes §8).
      *
      * The name is real, so the symbol still aggregates with every other version of its
      * package (`symbol_key`). But `.` names no version, so two strings carrying it are not
      * the same code: see [[isRepoScoped]].
      */
    def hasUnknownVersion: Boolean = packageVersion == PackageCoordinates.SentinelName

    /** Whether the exact hash ([[SymbolKeys.symbolHash]]) needs the repository: for a
      * sentinel package (notes §8), and for a package of unknown version. Without the
      * repository, two repositories that each indexed `example.com/m .` would share a
      * definition, and a reference would resolve to the other one as an exact match.
      */
    def isRepoScoped: Boolean = isSentinelPackage || hasUnknownVersion

    def descriptorList: Either[ScipSymbolError, List[Descriptor]] =
      Descriptor.parseAll(descriptors)

    /** The most we can show for a symbol we failed to resolve.
      *
      * `Index.external_symbols` is not ingested (notes §2), so a reference to a
      * dependency carries the symbol string and nothing else — no kind, no display name,
      * no signature. When the join misses there is no metadata to degrade to, only the
      * descriptors we can parse back out of the string ourselves (spec §1).
      */
    def fallbackDisplayName: Option[String] =
      descriptorList.toOption.flatMap(_.lastOption).map(_.name)

    /** Re-encodes the wire form from the parsed fields.
      *
      * Round-trips byte-for-byte for everything scip-java emits, because the indexer
      * quotes exactly when it must. It is *canonical* rather than verbatim: an input
      * carrying a redundant backtick quote would come back unquoted. [[text]] is the
      * join key for that reason — this exists to check the parse, not to produce keys.
      */
    def render: String =
      s"$scheme $manager ${Global.quote(packageName)} ${Global.quote(packageVersion)} $descriptors"

    /** The same scheme, manager and descriptors in another package: the symbol a build
      * that compiled against `name` at `version` writes for this one. It is how a symbol is
      * looked up, exactly, under a package stated to carry the same code (ADR 0051).
      */
    def under(name: String, version: String): Global = {
      val moved = copy(packageName = name, packageVersion = version)
      moved.copy(text = moved.render)
    }
  }

  object Global {

    /** Mirrors `Package.encode`: quote only when the field contains a space. */
    private def quote(field: String): String =
      if field.contains(" ") then s"`$field`" else field
  }

  /** The space is load-bearing — it disambiguates from a package literally named
    * `local` (notes §7). Matches `ScipSymbols.isLocal`.
    */
  private val LocalPrefix: String = "local "

  def parse(text: String): Either[ScipSymbolError, ScipSymbol] =
    if text.isEmpty then Left(ScipSymbolError.Empty)
    else if text.startsWith(LocalPrefix) then parseLocal(text)
    else parseGlobal(text)

  private def parseLocal(text: String): Either[ScipSymbolError, ScipSymbol] =
    text.substring(LocalPrefix.length).toIntOption match {
      case Some(id) if id >= 0 => Right(Local(text, id))
      case _                   => Left(ScipSymbolError.MalformedLocal(text))
    }

  private def parseGlobal(text: String): Either[ScipSymbolError, ScipSymbol] =
    for {
      (scheme, afterScheme)   <- readField(text, 0, "scheme")
      (manager, afterManager) <- readField(text, afterScheme, "manager")
      (name, afterName)       <- readField(text, afterManager, "package name")
      _                       <- nonEmpty(text, "package name", name)
      (version, afterVersion) <- readField(text, afterName, "package version")
      _                       <- nonEmpty(text, "package version", version)
      descriptors             <- Either.cond(
                       afterVersion < text.length,
                       text.substring(afterVersion),
                       ScipSymbolError.EmptyDescriptors(text)
                     )
    } yield Global(text, scheme, manager, name, version, descriptors)

  /** `readField` happily returns an empty string for two adjacent spaces — "the field
    * ends where it started" is a valid read, not a parse failure — so emptiness has to be
    * checked separately. Only `name` and `version` call this: they are the fields
    * [[PackageCoordinates]] classifies, and nothing downstream can do anything sound with
    * an empty one. `.` (the sentinel) is a real, non-empty string, so it passes through.
    */
  private def nonEmpty(text: String, field: String, value: String): Either[ScipSymbolError, Unit] =
    Either.cond(value.nonEmpty, (), ScipSymbolError.EmptyField(text, field))

  /** Reads one space-delimited coordinate field, honouring the backtick quoting that
    * `Package.scipTypedEncoding` applies when a name or version contains a space.
    *
    * Only the four coordinate fields are scanned this way; everything after the version
    * is the descriptor suffix and is taken whole. That matters, because a backticked
    * descriptor name may itself contain spaces, and splitting the symbol on whitespace
    * would cut it in half.
    *
    * A quote runs to the *first* following backtick. scip-java wraps without escaping, so
    * a field containing a backtick would be ambiguous on the wire — but package names and
    * versions cannot contain one, so the ambiguity is unreachable in practice.
    */
  private def readField(
      text: String,
      from: Int,
      field: String
  ): Either[ScipSymbolError, (String, Int)] =
    if from >= text.length then Left(ScipSymbolError.MissingField(text, field))
    else if text.charAt(from) == '`' then {
      val close = text.indexOf('`', from + 1)
      if close < 0 then Left(ScipSymbolError.UnterminatedQuote(text, from))
      else if close + 1 >= text.length || text.charAt(close + 1) != ' ' then
        Left(ScipSymbolError.MissingField(text, field))
      else Right((text.substring(from + 1, close), close + 2))
    } else
      text.indexOf(' ', from) match {
        case -1    => Left(ScipSymbolError.MissingField(text, field))
        case space => Right((text.substring(from, space), space + 1))
      }
}
