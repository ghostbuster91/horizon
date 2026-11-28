package horizon.scip

/** Spec §8 lists two of these as named verification items — the exact cross-repo join
  * (§8.1) and sentinel isolation (§8.2). §8.2 in particular is called out as "the
  * correctness invariant that replaced the old onboarding risk", because getting it
  * wrong does not degrade navigation, it produces *wrong* navigation.
  */
class SymbolKeysTest extends munit.FunSuite:

  private val repoA = RepoId(1)
  private val repoB = RepoId(2)

  private def global(text: String): ScipSymbol.Global =
    ScipSymbol.parse(text) match
      case Right(g: ScipSymbol.Global) => g
      case other                       => fail(s"expected a global symbol, got $other")

  // --- §8.1: the cross-repo join -------------------------------------------------

  test("an attributed symbol hashes identically in every repo"):
    // This *is* the product thesis (spec §1). A reference emitted compiling the consumer
    // and the definition emitted compiling the library are the same string, so they must
    // be the same key — otherwise there is no cross-repo navigation at all.
    val text = "scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#bar()."
    assertEquals(SymbolKeys.symbolHash(global(text), repoA), SymbolKeys.symbolHash(global(text), repoB))

  // --- §8.2: sentinel isolation --------------------------------------------------

  test("sentinel symbols from different repos never share a hash"):
    // Two unrelated leaf services each containing a `minimized/Methods#` emit
    // byte-identical strings (notes §8). Merging them would send go-to-definition into
    // another team's code.
    val g = global("scip-java maven . . minimized/Methods#")
    assertNotEquals(SymbolKeys.symbolHash(g, repoA), SymbolKeys.symbolHash(g, repoB))

  test("sentinel symbols from different repos never share an aggregation key"):
    // Same hazard on the references side: without repo scoping, "find references to
    // Methods#create()" would return hits from every service with a class of that name.
    val g = global("scip-java maven . . minimized/Methods#create().")
    assertNotEquals(SymbolKeys.symbolKey(g, repoA), SymbolKeys.symbolKey(g, repoB))

  test("a sentinel symbol is stable within its own repo"):
    // Intra-repo navigation must work normally — sentinel symbols are unique inside one
    // snapshot, and leaf repos are the common case (spec §7).
    val g = global("scip-java maven . . minimized/Methods#")
    assertEquals(SymbolKeys.symbolHash(g, repoA), SymbolKeys.symbolHash(g, repoA))
    assertEquals(SymbolKeys.symbolKey(g, repoA), SymbolKeys.symbolKey(g, repoA))

  // --- the two keys answer different questions -----------------------------------

  private val v123 = global("scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#bar().")
  private val v130 = global("scip-java maven maven/com.example/mylib 1.3.0 com/example/Foo#bar().")

  test("symbolHash is version-sensitive — exact definition resolution"):
    assertNotEquals(SymbolKeys.symbolHash(v123, repoA), SymbolKeys.symbolHash(v130, repoA))

  test("symbolKey is version-blind — reference aggregation"):
    // Otherwise "who calls mylib Foo#bar()" fragments into one answer per pinned version,
    // which is useless for impact analysis (spec §2).
    assertEquals(SymbolKeys.symbolKey(v123, repoA), SymbolKeys.symbolKey(v130, repoA))

  test("JDK symbols aggregate across JDK versions"):
    val jdk17 = global("scip-java maven jdk 17 java/lang/String#")
    val jdk25 = global("scip-java maven jdk 25 java/lang/String#")
    assertEquals(SymbolKeys.symbolKey(jdk17, repoA), SymbolKeys.symbolKey(jdk25, repoA))
    assertNotEquals(SymbolKeys.symbolHash(jdk17, repoA), SymbolKeys.symbolHash(jdk25, repoA))

  test("symbolKey still separates packages and descriptors"):
    val a = global("scip-java maven maven/x/a 1.0 bc/Foo#")
    val b = global("scip-java maven maven/x/ab 1.0 c/Foo#")
    // Both have the same concatenation, "maven/x/abc/Foo#". Length-framing is what keeps
    // them apart; a naive concatenation would merge two unrelated libraries' symbols.
    assertEquals(a.packageName + a.descriptors, b.packageName + b.descriptors)
    assertNotEquals(SymbolKeys.symbolKey(a, repoA), SymbolKeys.symbolKey(b, repoA))

  test("overloads are distinct under both keys"):
    val bare = global("scip-java maven maven/x/lib 1.0 Foo#overload().")
    val plus = global("scip-java maven maven/x/lib 1.0 Foo#overload(+1).")
    assertNotEquals(SymbolKeys.symbolHash(bare, repoA), SymbolKeys.symbolHash(plus, repoA))
    assertNotEquals(SymbolKeys.symbolKey(bare, repoA), SymbolKeys.symbolKey(plus, repoA))

  test("`of` agrees with the individual functions"):
    val both = SymbolKeys.of(v123, repoA)
    assertEquals(both.hash, SymbolKeys.symbolHash(v123, repoA))
    assertEquals(both.key, SymbolKeys.symbolKey(v123, repoA))

  // --- properties of the digest construction -------------------------------------

  test("hash and key domains do not overlap"):
    // Four constructions share one hash function, so they are tagged apart. Comparing
    // the underlying digests is the only way to state this — the opaque types otherwise
    // make it un-expressible, which is itself the point.
    val keys = List(
      SymbolKeys.symbolHash(v123, repoA): Digest128,
      SymbolKeys.symbolKey(v123, repoA): Digest128,
      SymbolKeys.symbolHash(global("scip-java maven . . Foo#"), repoA): Digest128,
      SymbolKeys.symbolKey(global("scip-java maven . . Foo#"), repoA): Digest128
    )
    assertEquals(keys.distinct.size, keys.size)

  test("digests are pinned, because they are persisted join keys"):
    // These are primary keys in a shared database and are written by one process and read
    // by another. Changing the framing silently is a data migration, so it has to break a
    // test. Regenerate deliberately, never casually.
    assertEquals(SymbolKeys.symbolHash(v123, repoA).toHex, "c15b3c84100d6a15450f42bf2ea68e92")
    assertEquals(SymbolKeys.symbolKey(v123, repoA).toHex, "2c36704bfe8b339d95b5f8a921e9f2c1")
    val sentinel = global("scip-java maven . . minimized/Methods#")
    assertEquals(SymbolKeys.symbolHash(sentinel, repoA).toHex, "3e2ff72d8daf30901a5450e92d7773fb")
    assertEquals(SymbolKeys.symbolKey(sentinel, repoA).toHex, "9db21755f40ca27b329aaa22a5a9f8a3")

  test("a digest is 16 bytes, big-endian, matching its hex"):
    val bytes = SymbolKeys.symbolHash(v123, repoA).toBytes
    assertEquals(bytes.length, 16)
    assertEquals(bytes.map(b => f"${b & 0xff}%02x").mkString, SymbolKeys.symbolHash(v123, repoA).toHex)
