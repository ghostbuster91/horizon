package horizon.resolution

import weaver.SimpleIOSuite

/** [[VersionOrder]] in isolation, no Postgres needed — it is a pure function, and the
  * ranking rule of spec §2 step 4 deserves cases of its own rather than only ever being
  * exercised indirectly through [[DefinitionResolutionSuite]].
  */
object VersionOrderSuite extends SimpleIOSuite {

  private def lt(a: String, b: String) = expect(VersionOrder.compare(a, b) < 0)
  private def gt(a: String, b: String) = expect(VersionOrder.compare(a, b) > 0)
  private def eq(a: String, b: String) = expect(VersionOrder.compare(a, b) == 0)

  pureTest("numeric components compare by magnitude, not lexically") {
    lt("1.2.3", "1.10.0")
  }

  pureTest("a shorter version with trailing zero components is equivalent") {
    eq("1.2", "1.2.0")
  }

  pureTest("a trailing nonzero component outranks running out of components") {
    gt("1.2.0.1", "1.2.0")
  }

  pureTest("a release outranks its own release candidate") {
    gt("1.2.0", "1.2.0-rc1")
  }

  pureTest("release candidates order by their own trailing number") {
    lt("1.2.0-rc1", "1.2.0-rc2")
  }

  pureTest("qualifiers order lexically where no numeric rank exists") {
    lt("1.2.0-beta", "1.2.0-rc")
  }

  pureTest("equal versions compare equal") {
    eq("1.2.3", "1.2.3")
  }
}
