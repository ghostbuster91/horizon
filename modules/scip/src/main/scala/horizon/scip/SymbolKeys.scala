package horizon.scip

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8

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
    */
  def symbolHash(symbol: ScipSymbol.Global, repo: RepoId): SymbolHash =
    if symbol.isSentinelPackage then Framed(Tag.HashRepoScoped).long(repo.value).rest(symbol.text)
    else Framed(Tag.HashGlobal).rest(symbol.text)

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
    if symbol.isSentinelPackage then
      Framed(Tag.KeyRepoScoped).long(repo.value).field(symbol.packageName).rest(symbol.descriptors)
    else Framed(Tag.KeyGlobal).field(symbol.packageName).rest(symbol.descriptors)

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
    * last field needs no length, so it terminates the builder.
    */
  private final class Framed(tag: Byte) {
    private val out = new ByteArrayOutputStream(96)
    out.write(tag.toInt)

    def long(value: Long): this.type = {
      var shift = 56
      while shift >= 0 do {
        out.write(((value >>> shift) & 0xff).toInt)
        shift -= 8
      }
      this
    }

    def field(value: String): this.type = {
      val bytes = value.getBytes(UTF_8)
      out.write((bytes.length >>> 24) & 0xff)
      out.write((bytes.length >>> 16) & 0xff)
      out.write((bytes.length >>> 8) & 0xff)
      out.write(bytes.length & 0xff)
      out.write(bytes)
      this
    }

    def rest(value: String): Digest128 = {
      out.write(value.getBytes(UTF_8))
      Digest128.sha256(out.toByteArray)
    }
  }
}
