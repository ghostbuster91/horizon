package horizon.scip

import scodec.bits.ByteVector

/** The two hash keys every join in Horizon runs through (spec §2).
  *
  * They are **not** primary-and-fallback. They answer two different questions, and
  * conflating them is the mistake this file exists to prevent — hence two distinct
  * opaque types, so a key cannot be passed where a hash is wanted:
  *
  *   - [[SymbolHash]] — the full symbol string, **version included**. Exact identity.
  *     Definition resolution uses this: a reference recorded in repo A names an
  *     immutable released artifact, so `mylib 1.2.3` is the same bytes forever and the
  *     `(+N)` overload numbering frozen into that snapshot is exactly the numbering A
  *     compiled against (notes §12). One hash lookup, no ranking, no version algebra.
  *
  *   - [[SymbolKey]] — `(scheme, package name, descriptors)` with the **version
  *     dropped**. Reference aggregation uses this. "Who across the organization calls
  *     `mylib Foo#bar()`" is a question about an API, not about one artifact, and an
  *     answer split into "40 callers on 1.2.3, 12 on 1.3.0" is useless for impact
  *     analysis. Same reason `java/lang/String#` must not fragment across `jdk 17` and
  *     `jdk 25`.
  *
  * So the stripped key is right for `Symbol.references` and wrong for
  * `Symbol.definition`.
  */
object SymbolKeys {

  /** Exact symbol identity, version included. Unique key of the `symbol` table. */
  opaque type SymbolHash <: Digest128 = Digest128

  /** Version-stripped identity, for reference aggregation across versions. */
  opaque type SymbolKey <: Digest128 = Digest128

  /** Both keys for one symbol. Ingest always needs the pair, and computing them together
    * is what keeps the repo-scoping decision from being made twice and differently.
    */
  final case class Both(hash: SymbolHash, key: SymbolKey)

  def of(symbol: ScipSymbol.Global, repo: RepoId): Both =
    Both(symbolHash(symbol, repo), symbolKey(symbol, repo))

  /** Hashes the full symbol string.
    *
    * `repo` is required even though it is usually unused, and that is the point. A
    * sentinel-package symbol (notes §8) **must** be scoped to its repository: two
    * unrelated leaf repositories genuinely emit `scip-java maven . . minimized/Methods#`
    * for their own identically-named classes. Hashing the string alone would merge them,
    * and the result is not a missing link but a confidently *wrong* one — go-to-definition
    * landing in another team's service. Leaf repositories are the common case (spec §7),
    * so this is the hot path.
    *
    * Making the repository a parameter rather than an `Option` removes the only way to
    * get it wrong: there is no overload that forgets it.
    *
    * A package with a name and an unknown version (`example.com/m .`, scip-go) is scoped
    * the same way, but only here: the hash claims "the same version", which `.` cannot
    * back, while [[symbolKey]] drops the version anyway, so its references still
    * aggregate with every other version of the package. See
    * [[ScipSymbol.Global.isRepoScoped]].
    */
  def symbolHash(symbol: ScipSymbol.Global, repo: RepoId): SymbolHash =
    if (symbol.isRepoScoped) preImage(Tag.HashRepoScoped, Some(repo), Nil, symbol.text)
    else preImage(Tag.HashGlobal, None, Nil, symbol.text)

  /** Hashes `(scheme, package name, descriptors)`, dropping the version.
    *
    * Repo-scoped for sentinel symbols for the same reason as [[symbolHash]]: without it,
    * "find references to `Methods#create()`" in one service would return hits from every
    * other service that happens to contain a class of that name.
    *
    * The scheme is in the key (ADR 0048): it is the one thing in a symbol string that says
    * which language's indexer wrote it. A Smithy shape `com.example.greeter#Input` and the
    * class generated for it are naturally the same descriptors in the same package, and
    * are two symbols: their references must not merge, and an edge between them has to
    * join two keys to be walked at all. So two indexers whose symbols should aggregate
    * write one scheme, as scip-java does for Java, Scala and Kotlin. The manager stays
    * out: the package name already carries it (`maven/<g>/<a>`, `jdk`).
    */
  def symbolKey(symbol: ScipSymbol.Global, repo: RepoId): SymbolKey =
    if (symbol.isSentinelPackage)
      preImage(
        Tag.KeyRepoScoped,
        Some(repo),
        List(symbol.scheme, symbol.packageName),
        symbol.descriptors
      )
    else keyUnder(symbol.scheme, symbol.packageName, symbol.descriptors)

  /** The key of a scheme's descriptors under a package name: what [[symbolKey]] gives a
    * symbol of that package, whatever its version. It is how a symbol is looked for under
    * another name of its package (ADR 0051), without a symbol string to parse.
    *
    * Never for the sentinel package, whose key needs its repository and which has no
    * other name.
    */
  def keyUnder(scheme: String, packageName: String, descriptors: String): SymbolKey =
    preImage(Tag.KeyGlobal, None, List(scheme, packageName), descriptors)

  /** Hashes `(scheme, descriptors)`, dropping the package altogether: what a symbol is
    * called inside its package, whichever name the package goes by (ADR 0051).
    *
    * Two symbols with one name key are one symbol exactly when their packages are one
    * package, and that is a fact the database holds (`package_alias`) and this cannot
    * know. So the key is stored beside the package name, and "the same symbol under
    * another name of its package" is a join on the two, in SQL: no key has to be computed
    * to walk from one name to the other. It is not [[symbolKey]] with a field left out by
    * accident. A symbol is never looked up by this alone, which `Seq#map` of two unrelated
    * libraries would share.
    *
    * Never repository-scoped: a sentinel symbol has no other name, and nothing joins on
    * its name key.
    */
  def nameKey(symbol: ScipSymbol.Global): Digest128 =
    preImage(Tag.Name, None, List(symbol.scheme), symbol.descriptors)

  /** Domain separators. Distinct per (which key, how it is scoped) so that no two of the
    * constructions can ever produce the same digest for related inputs.
    *
    * The key's two are not `0x11` and `0x12`: those built the keys that had no scheme in
    * them (before ADR 0048), and a key from before must never be taken for one from after.
    */
  private object Tag {
    val HashGlobal: Byte     = 0x01
    val HashRepoScoped: Byte = 0x02
    val KeyGlobal: Byte      = 0x21
    val KeyRepoScoped: Byte  = 0x22
    val Name: Byte           = 0x31
  }

  /** Builds the pre-image.
    *
    * Fields are length-prefixed rather than concatenated, because plain concatenation
    * makes `("a", "bc")` and `("ab", "c")` the same bytes — and with the version dropped,
    * the key's inputs are exactly a package name followed by a descriptor string. The
    * last field carries no length, because nothing follows it.
    *
    * A `ByteVector` rather than a mutable builder: the pre-image is a value, concatenation
    * is how it is described, and the framing is then readable as one expression instead of
    * a sequence of writes whose order you have to trace.
    */
  private def preImage(
      tag: Byte,
      repo: Option[RepoId],
      fields: List[String],
      rest: String
  ): Digest128 =
    Digest128.sha256(
      ByteVector(tag) ++
        repo.map(id => ByteVector.fromLong(id.value)).getOrElse(ByteVector.empty) ++
        fields.foldLeft(ByteVector.empty)((acc, field) => acc ++ lengthPrefixed(field)) ++
        ByteVector.encodeUtf8(rest).fold(throw _, identity)
    )

  /** A four-byte big-endian length, then the UTF-8 bytes. */
  private def lengthPrefixed(field: String): ByteVector = {
    val bytes = ByteVector.encodeUtf8(field).fold(throw _, identity)
    ByteVector.fromInt(bytes.size.toInt) ++ bytes
  }
}
