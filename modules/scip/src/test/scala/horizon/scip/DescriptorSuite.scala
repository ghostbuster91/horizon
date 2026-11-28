package horizon.scip

import weaver.{Expectations, SimpleIOSuite}

import horizon.scip.Descriptor.Kind

/** The first block of cases is a direct transcription of scip-java's own
  * `SymbolDescriptorTest`, so a divergence between its parser and ours shows up as a
  * failure here rather than as mis-navigation in production.
  */
object DescriptorSuite extends SimpleIOSuite {

  private def check(descriptors: String, expected: Descriptor*): Expectations =
    expect.same(Right(expected.toList), Descriptor.parseAll(descriptors))

  pureTest("top-level type") {
    check("Test#", Descriptor(Kind.Type, "Test"))
  }

  pureTest("type in package") {
    check("sample/Test#", Descriptor(Kind.Package, "sample"), Descriptor(Kind.Type, "Test"))
  }

  pureTest("method") {
    check(
      "sample/Test#m1().",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Method, "m1", "()")
    )
  }

  pureTest("parameter") {
    check(
      "sample/Test#m1().(t1)",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Method, "m1", "()"),
      Descriptor(Kind.Parameter, "t1")
    )
  }

  pureTest("type parameter") {
    check(
      "sample/Test#m1().[T1]",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Method, "m1", "()"),
      Descriptor(Kind.TypeParameter, "T1")
    )
  }

  pureTest("term") {
    check(
      "sample/Test#field.",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Term, "field")
    )
  }

  pureTest("constructor is backtick-quoted") {
    check(
      "sample/Test#`<init>`().",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Method, "<init>", "()")
    )
  }

  pureTest("inner type") {
    check(
      "sample/Test#Inner#",
      Descriptor(Kind.Package, "sample"),
      Descriptor(Kind.Type, "Test"),
      Descriptor(Kind.Type, "Inner")
    )
  }

  pureTest("package descriptor") {
    check("sample/", Descriptor(Kind.Package, "sample"))
  }

  pureTest("overload disambiguators are kept verbatim, parentheses and all") {
    // notes §12: the number is a declaration-order ordinal, not a signature. It is a
    // tie-breaker we must carry through unchanged and must not interpret.
    expect.same(
      Right(Descriptor(Kind.Method, "overload", "(+1)")),
      Descriptor.parseAll("minimized/Methods#overload(+1).").map(_.last)
    )
  }

  pureTest("a backtick-quoted name may contain the grammar's own sigils") {
    // encodeName quotes anything that is not a plain Java identifier, with no escaping
    // inside the quotes — so the parser cannot shortcut by scanning for sigils.
    check("`a#b/c.`#", Descriptor(Kind.Type, "a#b/c."))
  }

  pureTest("a quoted name may contain spaces") {
    check(
      "Foo#`my method`().",
      Descriptor(Kind.Type, "Foo"),
      Descriptor(Kind.Method, "my method", "()")
    )
  }

  pureTest("each kind encodes with its own trailing sigil") {
    expect.all(
      Descriptor(Kind.Type, "Foo").encode == "Foo#",
      Descriptor(Kind.Term, "value").encode == "value.",
      Descriptor(Kind.Method, "m", "(+2)").encode == "m(+2).",
      Descriptor(Kind.Package, "sample").encode == "sample/",
      Descriptor(Kind.Parameter, "x").encode == "(x)",
      Descriptor(Kind.TypeParameter, "T").encode == "[T]"
    )
  }

  pureTest("encoding quotes exactly when the name is not a Java identifier") {
    expect.all(
      Descriptor(Kind.Method, "<init>").encode == "`<init>`.",
      Descriptor(Kind.Type, "").encode == "``#",
      // Digits are identifier *parts* but not identifier *starts*.
      Descriptor(Kind.Type, "1abc").encode == "`1abc`#",
      Descriptor(Kind.Type, "abc1").encode == "abc1#"
    )
  }

  pureTest("malformed descriptors are reported, never thrown") {
    // Reaching the front of the string mid-name, a missing trailing sigil, an unbalanced
    // bracket, and the empty string. Each must cost one symbol and nothing else.
    forEach(List("#", "Foo", "Foo#m().(x", "Foo#[T", "")) { bad =>
      expect(Descriptor.parseAll(bad).isLeft)
    }
  }

  pureTest("a failure points at the offending position") {
    Descriptor.parseAll("Foo") match {
      case Left(error: ScipSymbolError.MalformedDescriptor) => expect.same("Foo", error.descriptors)
      case other                                            => failure(s"unexpected: $other")
    }
  }
}
