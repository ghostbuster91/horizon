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
  *   - [[SymbolKey]] — `(package name, descriptors)` with the **version dropped**.
  *     Reference aggregation uses this. "Who across the organization calls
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

  /** Hashes `(package name, descriptors)`, dropping the version.
    *
    * Repo-scoped for sentinel symbols for the same reason as [[symbolHash]]: without it,
    * "find references to `Methods#create()`" in one service would return hits from every
    * other service that happens to contain a class of that name.
    *
    * Scheme and manager are deliberately *excluded*, following spec §2. They would make
    * the key marginally harder to collide, but they would also split aggregation if the
    * same artifact were ever indexed under two tool names — and the package name already
    * carries the manager's identity in practice (`maven/<g>/<a>`, `jdk`).
    */
  def symbolKey(symbol: ScipSymbol.Global, repo: RepoId): SymbolKey =
    if (symbol.isSentinelPackage)
      preImage(Tag.KeyRepoScoped, Some(repo), List(symbol.packageName), symbol.descriptors)
    else preImage(Tag.KeyGlobal, None, List(symbol.packageName), symbol.descriptors)

  /** Domain separators. Distinct per (which key, how it is scoped) so that no two of the
    * four constructions can ever produce the same digest for related inputs.
    */
  private object Tag {
    val HashGlobal: Byte     = 0x01
    val HashRepoScoped: Byte = 0x02
    val KeyGlobal: Byte      = 0x11
    val KeyRepoScoped: Byte  = 0x12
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
