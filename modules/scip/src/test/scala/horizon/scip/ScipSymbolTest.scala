package horizon.scip

class ScipSymbolTest extends munit.FunSuite:

  private def global(text: String): ScipSymbol.Global =
    ScipSymbol.parse(text) match
      case Right(g: ScipSymbol.Global) => g
      case other                       => fail(s"expected a global symbol, got $other")

  test("a properly-attributed dependency symbol splits into its five fields"):
    // The exact string from notes §9.
    val g = global(
      "scip-java maven maven/com.google.guava/guava 31.1-jre com/google/common/collect/ImmutableList#"
    )
    assertEquals(g.scheme, "scip-java")
    assertEquals(g.manager, "maven")
    assertEquals(g.packageName, "maven/com.google.guava/guava")
    assertEquals(g.packageVersion, "31.1-jre")
    assertEquals(g.descriptors, "com/google/common/collect/ImmutableList#")
    assertEquals(
      g.coordinates,
      PackageCoordinates.Maven("com.google.guava", "guava", "31.1-jre")
    )
    assert(!g.isSentinelPackage)

  test("the manager is always 'maven', so the package name is the discriminator"):
    // notes §9: `maven jdk 17` is a JDK symbol despite the manager field.
    assertEquals(global("scip-java maven jdk 17 java/lang/String#").coordinates, PackageCoordinates.Jdk("17"))

  test("'. .' is the unknown-package sentinel"):
    val g = global("scip-java maven . . minimized/Methods#")
    assert(g.isSentinelPackage)
    assertEquals(g.coordinates, PackageCoordinates.Unknown)

  test("a missing package name is sentinel regardless of what the version says"):
    // isSentinelPackage keys on the name alone: a symbol with no package is not globally
    // joinable whatever its version field holds, and the safe error is to over-scope.
    assert(global("scip-java maven . 1.0 minimized/Methods#").isSentinelPackage)

  test("an unrecognised package name is preserved, not guessed at"):
    assertEquals(
      global("scip-java npm react 18.2.0 Component#").coordinates,
      PackageCoordinates.Other("react", "18.2.0")
    )
    // Three slash-separated parts are required; anything else is not a maven coordinate.
    assertEquals(
      global("scip-java maven maven/onlygroup 1.0 Foo#").coordinates,
      PackageCoordinates.Other("maven/onlygroup", "1.0")
    )

  test("coordinates round-trip back to the wire fields"):
    val coords = List(
      PackageCoordinates.Unknown,
      PackageCoordinates.Jdk("25"),
      PackageCoordinates.Maven("com.example", "mylib", "1.2.3"),
      PackageCoordinates.Other("react", "18.2.0")
    )
    coords.foreach(c => assertEquals(PackageCoordinates.classify(c.packageName, c.packageVersion), c))

  test("backtick-quoted coordinate fields may contain spaces"):
    // Package.scipTypedEncoding quotes a name or version containing a space.
    val g = global("scip-java maven `my pkg` `1.0 beta` Foo#")
    assertEquals(g.packageName, "my pkg")
    assertEquals(g.packageVersion, "1.0 beta")
    assertEquals(g.descriptors, "Foo#")
    assertEquals(g.render, "scip-java maven `my pkg` `1.0 beta` Foo#")

  test("only the coordinates are space-delimited; the descriptor suffix is taken whole"):
    // A quoted descriptor name may contain spaces, so splitting the symbol on whitespace
    // would cut it in half.
    val g = global("scip-java maven . . Foo#`my method`().")
    assertEquals(g.descriptors, "Foo#`my method`().")
    assertEquals(g.fallbackDisplayName, Some("my method"))

  test("locals are parsed and numbered"):
    assertEquals(ScipSymbol.parse("local 0"), Right(ScipSymbol.Local("local 0", 0)))
    assertEquals(ScipSymbol.parse("local 13"), Right(ScipSymbol.Local("local 13", 13)))

  test("the space after 'local' is load-bearing"):
    // notes §7: without it, a package literally named `local` would be misread. This
    // string is a global symbol whose scheme happens to be `localish`.
    assertEquals(global("localish maven . . Foo#").scheme, "localish")

  test("a malformed local is an error, not a global symbol"):
    assertEquals(ScipSymbol.parse("local x"), Left(ScipSymbolError.MalformedLocal("local x")))

  test("the display name is the innermost descriptor"):
    assertEquals(global("scip-java maven . . minimized/Methods#overload(+1).").fallbackDisplayName, Some("overload"))
    assertEquals(global("scip-java maven . . minimized/Methods#`<init>`().").fallbackDisplayName, Some("<init>"))

  test("truncated symbols name the field they ran out at"):
    assertEquals(ScipSymbol.parse(""), Left(ScipSymbolError.Empty))
    assertEquals(
      ScipSymbol.parse("scip-java"),
      Left(ScipSymbolError.MissingField("scip-java", "scheme"))
    )
    assertEquals(
      ScipSymbol.parse("scip-java maven . ."),
      Left(ScipSymbolError.MissingField("scip-java maven . .", "package version"))
    )

  test("coordinates without descriptors are rejected"):
    val text = "scip-java maven . . "
    assertEquals(ScipSymbol.parse(text), Left(ScipSymbolError.EmptyDescriptors(text)))

  test("an unterminated quote is reported at its opening backtick"):
    val text = "scip-java maven `my pkg 1.0 Foo#"
    assertEquals(ScipSymbol.parse(text), Left(ScipSymbolError.UnterminatedQuote(text, 16)))

  test("descriptor errors are deferred, so a symbol with a bad suffix still keys correctly"):
    // Hashing reads the raw slices, so an unparseable descriptor suffix costs the display
    // name and nothing else. Failing the whole parse here would drop a usable join key.
    val g = global("scip-java maven . . Foo")
    assert(g.descriptorList.isLeft)
    assertEquals(g.fallbackDisplayName, None)
    assertEquals(g.render, g.text)
