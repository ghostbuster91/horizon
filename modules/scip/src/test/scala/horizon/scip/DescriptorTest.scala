package horizon.scip

import horizon.scip.Descriptor.Kind

/** The first block of cases is a direct transcription of scip-java's own
  * `SymbolDescriptorTest`, so a divergence between its parser and ours shows up as a
  * failure here rather than as mis-navigation in production.
  */
class DescriptorTest extends munit.FunSuite:

  private def check(descriptors: String, expected: Descriptor*): Unit =
    assertEquals(Descriptor.parseAll(descriptors), Right(expected.toList), descriptors)

  test("top-level type"):
    check("Test#", Descriptor(Kind.Type, "Test"))

  test("type in package"):
    check("sample/Test#", Descriptor(Kind.Package, "sample"), Descriptor(Kind.Type, "Test"))

  test("method"):
    check(
      "sample/Test#m1().",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Method, "m1", "()")
    )

  test("parameter"):
    check(
      "sample/Test#m1().(t1)",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Method, "m1", "()"),
      Descriptor(Kind.Parameter, "t1")
    )

  test("type parameter"):
    check(
      "sample/Test#m1().[T1]",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Method, "m1", "()"),
      Descriptor(Kind.TypeParameter, "T1")
    )

  test("term"):
    check(
      "sample/Test#field.",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Term, "field")
    )

  test("constructor is backtick-quoted"):
    check(
      "sample/Test#`<init>`().",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Method, "<init>", "()")
    )

  test("inner type"):
    check(
      "sample/Test#Inner#",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Type, "Inner")
    )

  test("package descriptor"):
    check("sample/", Descriptor(Kind.Package, "sample"))

  test("overload disambiguators are kept verbatim, parentheses and all"):
    // notes §12: the number is a declaration-order ordinal, not a signature. It is a
    // tie-breaker we must carry through unchanged and must not interpret.
    assertEquals(
      Descriptor.parseAll("minimized/Methods#overload(+1).").map(_.last),
      Right(Descriptor(Kind.Method, "overload", "(+1)"))
    )

  test("a backtick-quoted name may contain the grammar's own sigils"):
    // encodeName quotes anything that is not a plain Java identifier, with no escaping
    // inside the quotes — so the parser cannot shortcut by scanning for sigils.
    check("`a#b/c.`#", Descriptor(Kind.Type, "a#b/c."))

  test("a quoted name may contain spaces"):
    check("Foo#`my method`().", Descriptor(Kind.Type, "Foo"), Descriptor(Kind.Method, "my method", "()"))

  test("each kind encodes with its own trailing sigil"):
    assertEquals(Descriptor(Kind.Type, "Foo").encode, "Foo#")
    assertEquals(Descriptor(Kind.Term, "value").encode, "value.")
    assertEquals(Descriptor(Kind.Method, "m", "(+2)").encode, "m(+2).")
    assertEquals(Descriptor(Kind.Package, "sample").encode, "sample/")
    assertEquals(Descriptor(Kind.Parameter, "x").encode, "(x)")
    assertEquals(Descriptor(Kind.TypeParameter, "T").encode, "[T]")

  test("encoding quotes exactly when the name is not a Java identifier"):
    assertEquals(Descriptor(Kind.Method, "<init>").encode, "`<init>`.")
    assertEquals(Descriptor(Kind.Type, "").encode, "``#")
    // Digits are identifier *parts* but not identifier *starts*.
    assertEquals(Descriptor(Kind.Type, "1abc").encode, "`1abc`#")
    assertEquals(Descriptor(Kind.Type, "abc1").encode, "abc1#")

  test("malformed descriptors are reported, never thrown"):
    // Reaching the front of the string mid-name, a missing trailing sigil, an unbalanced
    // bracket, and the empty string. Each must cost one symbol and nothing else.
    List("#", "Foo", "Foo#m().(x", "Foo#[T", "").foreach: bad =>
      assert(Descriptor.parseAll(bad).isLeft, s"expected a failure for: '$bad'")

  test("a failure points at the offending position"):
    Descriptor.parseAll("Foo") match
      case Left(err: ScipSymbolError.MalformedDescriptor) => assertEquals(err.descriptors, "Foo")
      case other                                          => fail(s"unexpected: $other")
