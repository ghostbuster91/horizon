package horizon.scip

import weaver.{Expectations, SimpleIOSuite}

object ScipSymbolSuite extends SimpleIOSuite {

  private def global(text: String): ScipSymbol.Global =
    ScipSymbol.parse(text) match {
      case Right(g: ScipSymbol.Global) => g
      case other                       => throw AssertionError(s"expected a global symbol, got $other")
    }

  pureTest("a properly-attributed dependency symbol splits into its five fields") {
    // The exact string from notes §9.
    val g = global(
      "scip-java maven maven/com.google.guava/guava 31.1-jre com/google/common/collect/ImmutableList#"
    )
    expect.same("scip-java", g.scheme) and
      expect.same("maven", g.manager) and
      expect.same("maven/com.google.guava/guava", g.packageName) and
      expect.same("31.1-jre", g.packageVersion) and
      expect.same("com/google/common/collect/ImmutableList#", g.descriptors) and
      expect.same(
        PackageCoordinates.Maven("com.google.guava", "guava", "31.1-jre"),
        g.coordinates
      ) and
      expect(!g.isSentinelPackage)
  }

  pureTest("the manager is always 'maven', so the package name is the discriminator") {
    // notes §9: `maven jdk 17` is a JDK symbol despite the manager field.
    expect.same(
      PackageCoordinates.Jdk("17"),
      global("scip-java maven jdk 17 java/lang/String#").coordinates
    )
  }

  pureTest("'. .' is the unknown-package sentinel") {
    val g = global("scip-java maven . . minimized/Methods#")
    expect(g.isSentinelPackage) and
      expect.same(PackageCoordinates.Unknown, g.coordinates)
  }

  pureTest("a missing package name is sentinel regardless of what the version says") {
    // isSentinelPackage keys on the name alone: a symbol with no package is not globally
    // joinable whatever its version field holds, and the safe error is to over-scope.
    expect(global("scip-java maven . 1.0 minimized/Methods#").isSentinelPackage)
  }

  pureTest("a package made local is the sentinel to everything that asks, and keeps its name") {
    val Right(symbol: ScipSymbol.Global) =
      ScipSymbol.parse("scip-java maven ./maven/com.acme/app . acme/Main#"): @unchecked
    expect(symbol.isSentinelPackage) and
      expect.same(PackageCoordinates.Unknown, symbol.coordinates) and
      expect.same("./maven/com.acme/app", symbol.packageName) and
      // A name that only begins with a dot is somebody's package.
      expect(!PackageCoordinates.isLocal(".config/tool")) and
      expect(!PackageCoordinates.isLocal("maven/com.acme/app"))
  }

  pureTest("a local name is the package's own, with the builds of one module under one") {
    expect.same("./maven/com.acme/app", PackageCoordinates.localName("maven/com.acme/app_3")) and
      expect.same(
        "./maven/com.acme/app",
        PackageCoordinates.localName("maven/com.acme/app_2.13")
      ) and
      expect.same(
        "./maven/com.acme/app",
        PackageCoordinates.localName("maven/com.acme/app_sjs1_3")
      ) and
      // No Scala suffix, and no Maven artifact: the name as it is.
      expect.same(
        "./maven/com.acme/guava",
        PackageCoordinates.localName("maven/com.acme/guava")
      ) and
      expect.same("./example.com/m", PackageCoordinates.localName("example.com/m")) and
      // Already local: said once.
      expect.same("./example.com/m", PackageCoordinates.localName("./example.com/m")) and
      expect.same(".", PackageCoordinates.localName("."))
  }

  pureTest("an unrecognised package name is preserved, not guessed at") {
    expect.same(
      PackageCoordinates.Other("react", "18.2.0"),
      global("scip-java npm react 18.2.0 Component#").coordinates
    ) and
      // Three slash-separated parts are required; anything else is not a maven coordinate.
      expect.same(
        PackageCoordinates.Other("maven/onlygroup", "1.0"),
        global("scip-java maven maven/onlygroup 1.0 Foo#").coordinates
      )
  }

  pureTest("coordinates round-trip back to the wire fields") {
    val coords = List(
      PackageCoordinates.Unknown,
      PackageCoordinates.Jdk("25"),
      PackageCoordinates.Maven("com.example", "mylib", "1.2.3"),
      PackageCoordinates.Other("react", "18.2.0")
    )
    forEach(coords)(c =>
      expect.same(c, PackageCoordinates.classify(c.packageName, c.packageVersion))
    )
  }

  pureTest("backtick-quoted coordinate fields may contain spaces") {
    // Package.scipTypedEncoding quotes a name or version containing a space.
    val g = global("scip-java maven `my pkg` `1.0 beta` Foo#")
    expect.same("my pkg", g.packageName) and
      expect.same("1.0 beta", g.packageVersion) and
      expect.same("Foo#", g.descriptors) and
      expect.same("scip-java maven `my pkg` `1.0 beta` Foo#", g.render)
  }

  pureTest("only the coordinates are space-delimited; the descriptor suffix is taken whole") {
    // A quoted descriptor name may contain spaces, so splitting the symbol on whitespace
    // would cut it in half.
    val g = global("scip-java maven . . Foo#`my method`().")
    expect.same("Foo#`my method`().", g.descriptors) and
      expect.same(Some("my method"), g.fallbackDisplayName)
  }

  pureTest("locals are parsed and numbered") {
    expect.same(Right(ScipSymbol.Local("local 0", 0)), ScipSymbol.parse("local 0")) and
      expect.same(Right(ScipSymbol.Local("local 13", 13)), ScipSymbol.parse("local 13"))
  }

  pureTest("the space after 'local' is load-bearing") {
    // notes §7: without it, a package literally named `local` would be misread. This
    // string is a global symbol whose scheme happens to be `localish`.
    expect.same("localish", global("localish maven . . Foo#").scheme)
  }

  pureTest("a malformed local is an error, not a global symbol") {
    expect.same(Left(ScipSymbolError.MalformedLocal("local x")), ScipSymbol.parse("local x"))
  }

  pureTest("the display name is the innermost descriptor") {
    expect.same(
      Some("overload"),
      global("scip-java maven . . minimized/Methods#overload(+1).").fallbackDisplayName
    ) and
      expect.same(
        Some("<init>"),
        global("scip-java maven . . minimized/Methods#`<init>`().").fallbackDisplayName
      )
  }

  pureTest("truncated symbols name the field they ran out at") {
    expect.same(Left(ScipSymbolError.Empty), ScipSymbol.parse("")) and
      expect.same(
        Left(ScipSymbolError.MissingField("scip-java", "scheme")),
        ScipSymbol.parse("scip-java")
      ) and
      expect.same(
        Left(ScipSymbolError.MissingField("scip-java maven . .", "package version")),
        ScipSymbol.parse("scip-java maven . .")
      )
  }

  pureTest("coordinates without descriptors are rejected") {
    val text = "scip-java maven . . "
    expect.same(Left(ScipSymbolError.EmptyDescriptors(text)), ScipSymbol.parse(text))
  }

  pureTest("an unterminated quote is reported at its opening backtick") {
    val text = "scip-java maven `my pkg 1.0 Foo#"
    expect.same(Left(ScipSymbolError.UnterminatedQuote(text, 16)), ScipSymbol.parse(text))
  }

  pureTest("descriptor errors are deferred, so a symbol with a bad suffix still keys correctly") {
    // Hashing reads the raw slices, so an unparseable descriptor suffix costs the display
    // name and nothing else. Failing the whole parse here would drop a usable join key.
    val g = global("scip-java maven . . Foo")
    expect(g.descriptorList.isLeft) and
      expect.same(None, g.fallbackDisplayName) and
      expect.same(g.text, g.render)
  }
}
