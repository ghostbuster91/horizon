package horizon.scip

import weaver.{Expectations, SimpleIOSuite}

/** Spec §8 lists two of these as named verification items — the exact cross-repo join
  * (§8.1) and sentinel isolation (§8.2). §8.2 in particular is called out as "the
  * correctness invariant that replaced the old onboarding risk", because getting it
  * wrong does not degrade navigation, it produces *wrong* navigation.
  */
object SymbolKeysSuite extends SimpleIOSuite {

  private val repoA = RepoId(1)
  private val repoB = RepoId(2)

  private def global(text: String): ScipSymbol.Global =
    ScipSymbol.parse(text) match {
      case Right(g: ScipSymbol.Global) => g
      case other                       => throw AssertionError(s"expected a global symbol, got $other")
    }

  // --- §8.1: the cross-repo join -------------------------------------------------

  pureTest("an attributed symbol hashes identically in every repo") {
    // This *is* the product thesis (spec §1). A reference emitted compiling the consumer
    // and the definition emitted compiling the library are the same string, so they must
    // be the same key — otherwise there is no cross-repo navigation at all.
    val text = "scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#bar()."
    expect.same(
      SymbolKeys.symbolHash(global(text), repoB),
      SymbolKeys.symbolHash(global(text), repoA)
    )
  }

  // --- §8.2: sentinel isolation --------------------------------------------------

  pureTest("sentinel symbols from different repos never share a hash") {
    // Two unrelated leaf services each containing a `minimized/Methods#` emit
    // byte-identical strings (notes §8). Merging them would send go-to-definition into
    // another team's code.
    val g = global("scip-java maven . . minimized/Methods#")
    expect(SymbolKeys.symbolHash(g, repoA) != SymbolKeys.symbolHash(g, repoB))
  }

  pureTest("sentinel symbols from different repos never share an aggregation key") {
    // Same hazard on the references side: without repo scoping, "find references to
    // Methods#create()" would return hits from every service with a class of that name.
    val g = global("scip-java maven . . minimized/Methods#create().")
    expect(SymbolKeys.symbolKey(g, repoA) != SymbolKeys.symbolKey(g, repoB))
  }

  pureTest("a sentinel symbol is stable within its own repo") {
    // Intra-repo navigation must work normally — sentinel symbols are unique inside one
    // snapshot, and leaf repos are the common case (spec §7).
    val g = global("scip-java maven . . minimized/Methods#")
    expect.same(SymbolKeys.symbolHash(g, repoA), SymbolKeys.symbolHash(g, repoA)) and
      expect.same(SymbolKeys.symbolKey(g, repoA), SymbolKeys.symbolKey(g, repoA))
  }

  // --- a package with no version (scip-go outside git) ---------------------------

  pureTest("a local package's symbols are their repository's, and one module's") {
    // ADR 0053: a package its repository's upload made local keeps its name, so that two
    // modules of one repository that each define `acme/Main#` are two symbols, and is the
    // sentinel in everything else: nothing of it is shared with another repository.
    val api    = global("scip-java maven ./maven/com.acme/api . acme/Main#")
    val worker = global("scip-java maven ./maven/com.acme/worker . acme/Main#")
    expect(api.isSentinelPackage) and
      expect(api.isRepoScoped) and
      expect(SymbolKeys.symbolHash(api, repoA) != SymbolKeys.symbolHash(api, repoB)) and
      expect(SymbolKeys.symbolKey(api, repoA) != SymbolKeys.symbolKey(api, repoB)) and
      expect(SymbolKeys.symbolHash(api, repoA) != SymbolKeys.symbolHash(worker, repoA)) and
      expect(SymbolKeys.symbolKey(api, repoA) != SymbolKeys.symbolKey(worker, repoA)) and
      expect.same(SymbolKeys.symbolKey(api, repoA), SymbolKeys.symbolKey(api, repoA)) and
      // Nor is it the package it was made from, in any repository.
      expect(
        SymbolKeys.symbolKey(api, repoA) !=
          SymbolKeys.symbolKey(global("scip-java maven maven/com.acme/api 1.0 acme/Main#"), repoA)
      )
  }

  pureTest("a symbol of unknown version never shares an exact hash across repos") {
    // scip-go writes `.` for the version of a module it cannot version. Two repositories
    // that both did would otherwise share a definition, resolved as an exact match.
    val g = global("scip-go gomod example.com/probe . `example.com/probe`/Tail().")
    expect(g.isRepoScoped) and
      expect(!g.isSentinelPackage) and
      expect(SymbolKeys.symbolHash(g, repoA) != SymbolKeys.symbolHash(g, repoB))
  }

  pureTest("a symbol of unknown version aggregates with the other versions of its package") {
    // The package name is real, so the version-blind key is the same in every repository
    // and the same as a versioned build's: references to the module still add up.
    val unknown   = global("scip-go gomod example.com/probe . `example.com/probe`/Tail().")
    val versioned = global("scip-go gomod example.com/probe v1.0.0 `example.com/probe`/Tail().")
    expect.same(SymbolKeys.symbolKey(unknown, repoA), SymbolKeys.symbolKey(unknown, repoB)) and
      expect.same(SymbolKeys.symbolKey(versioned, repoA), SymbolKeys.symbolKey(unknown, repoB))
  }

  // --- the two keys answer different questions -----------------------------------

  private val v123 = global("scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#bar().")
  private val v130 = global("scip-java maven maven/com.example/mylib 1.3.0 com/example/Foo#bar().")

  pureTest("symbolHash is version-sensitive — exact definition resolution") {
    expect(SymbolKeys.symbolHash(v123, repoA) != SymbolKeys.symbolHash(v130, repoA))
  }

  pureTest("symbolKey is version-blind — reference aggregation") {
    // Otherwise "who calls mylib Foo#bar()" fragments into one answer per pinned version,
    // which is useless for impact analysis (spec §2).
    expect.same(SymbolKeys.symbolKey(v130, repoA), SymbolKeys.symbolKey(v123, repoA))
  }

  pureTest("JDK symbols aggregate across JDK versions") {
    val jdk17 = global("scip-java maven jdk 17 java/lang/String#")
    val jdk25 = global("scip-java maven jdk 25 java/lang/String#")
    expect.same(SymbolKeys.symbolKey(jdk25, repoA), SymbolKeys.symbolKey(jdk17, repoA)) and
      expect(SymbolKeys.symbolHash(jdk17, repoA) != SymbolKeys.symbolHash(jdk25, repoA))
  }

  pureTest("symbolKey still separates packages and descriptors") {
    val a = global("scip-java maven maven/x/a 1.0 bc/Foo#")
    val b = global("scip-java maven maven/x/ab 1.0 c/Foo#")
    // Both have the same concatenation, "maven/x/abc/Foo#". Length-framing is what keeps
    // them apart; a naive concatenation would merge two unrelated libraries' symbols.
    expect.same(b.packageName + b.descriptors, a.packageName + a.descriptors) and
      expect(SymbolKeys.symbolKey(a, repoA) != SymbolKeys.symbolKey(b, repoA))
  }

  pureTest("overloads are distinct under both keys") {
    val bare = global("scip-java maven maven/x/lib 1.0 Foo#overload().")
    val plus = global("scip-java maven maven/x/lib 1.0 Foo#overload(+1).")
    expect(SymbolKeys.symbolHash(bare, repoA) != SymbolKeys.symbolHash(plus, repoA)) and
      expect(SymbolKeys.symbolKey(bare, repoA) != SymbolKeys.symbolKey(plus, repoA))
  }

  pureTest("`of` agrees with the individual functions") {
    val both = SymbolKeys.of(v123, repoA)
    expect.same(SymbolKeys.symbolHash(v123, repoA), both.hash) and
      expect.same(SymbolKeys.symbolKey(v123, repoA), both.key)
  }

  // --- the scheme (ADR 0048) and a package's other names (ADR 0051) -----------------

  pureTest("two schemes are two keys: a shape and the class generated for it never merge") {
    // The same package and descriptors, written by two indexers. Their references must not
    // add up, and an edge between them has to join two keys to be walked.
    val shape = global("scip-smithy maven maven/com.example/greeter 1.2.3 com/example/Input#")
    val clazz = global("scip-java maven maven/com.example/greeter 1.2.3 com/example/Input#")
    expect(SymbolKeys.symbolKey(shape, repoA) != SymbolKeys.symbolKey(clazz, repoA)) and
      expect(SymbolKeys.symbolHash(shape, repoA) != SymbolKeys.symbolHash(clazz, repoA))
  }

  pureTest("a sentinel symbol's key takes its scheme too") {
    val shape = global("scip-smithy maven . . com/example/Input#")
    val clazz = global("scip-java maven . . com/example/Input#")
    expect(SymbolKeys.symbolKey(shape, repoA) != SymbolKeys.symbolKey(clazz, repoA))
  }

  pureTest("the manager stays out of the key") {
    val maven = global("scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#")
    val other = global("scip-java gradle maven/com.example/mylib 1.2.3 com/example/Foo#")
    expect.same(SymbolKeys.symbolKey(maven, repoA), SymbolKeys.symbolKey(other, repoA))
  }

  pureTest("keyUnder is the key of the same descriptors in a package of that name") {
    val scala3  = global("scip-java maven maven/com.example/foo_3 1.2.3 com/example/Foo#bar().")
    val scala2  = global("scip-java maven maven/com.example/foo_2.13 1.2.3 com/example/Foo#bar().")
    val aliased =
      SymbolKeys.keyUnder(scala3.scheme, "maven/com.example/foo_2.13", scala3.descriptors)
    expect.same(SymbolKeys.symbolKey(scala2, repoA), aliased) and
      expect(SymbolKeys.symbolKey(scala3, repoA) != aliased)
  }

  pureTest("a symbol under another package is the string a build against that package writes") {
    val bundle    = global("scip-smithy maven maven/com.example/bundle 7.0.0 com/example/Input#")
    val namespace = global("scip-smithy maven maven/com.example/greeter 1.2.3 com/example/Input#")
    val moved     = bundle.under("maven/com.example/greeter", "1.2.3")
    expect.same(namespace.text, moved.text) and
      expect.same(SymbolKeys.symbolHash(namespace, repoA), SymbolKeys.symbolHash(moved, repoA))
  }

  // --- properties of the digest construction -------------------------------------

  pureTest("hash and key domains do not overlap") {
    // Four constructions share one hash function, so they are tagged apart. Comparing
    // the underlying digests is the only way to state this — the opaque types otherwise
    // make it un-expressible, which is itself the point.
    val keys = List(
      SymbolKeys.symbolHash(v123, repoA): Digest128,
      SymbolKeys.symbolKey(v123, repoA): Digest128,
      SymbolKeys.symbolHash(global("scip-java maven . . Foo#"), repoA): Digest128,
      SymbolKeys.symbolKey(global("scip-java maven . . Foo#"), repoA): Digest128
    )
    expect.same(keys.size, keys.distinct.size)
  }

  pureTest("digests are pinned, because they are persisted join keys") {
    // These are primary keys in a shared database and are written by one process and read
    // by another. Changing the framing silently is a data migration, so it has to break a
    // test. Regenerate deliberately, never casually.
    val sentinel = global("scip-java maven . . minimized/Methods#")
    expect.same("c15b3c84100d6a15450f42bf2ea68e92", SymbolKeys.symbolHash(v123, repoA).toHex) and
      expect.same("6e656b08af3275a02f8841bdfdf12809", SymbolKeys.symbolKey(v123, repoA).toHex) and
      expect.same(
        "3e2ff72d8daf30901a5450e92d7773fb",
        SymbolKeys.symbolHash(sentinel, repoA).toHex
      ) and
      expect.same("59c64b2ae29f6e3be2b486daee4d7767", SymbolKeys.symbolKey(sentinel, repoA).toHex)
  }

  pureTest("a digest is 16 bytes, big-endian, matching its hex") {
    val bytes = SymbolKeys.symbolHash(v123, repoA).toBytes
    expect.same(16, bytes.length) and
      expect.same(
        SymbolKeys.symbolHash(v123, repoA).toHex,
        bytes.map(b => f"${b & 0xff}%02x").mkString
      )
  }
}
