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

  // --- pickBest, with the version strings scip-go writes -------------------------

  private def pick(target: String, candidates: String*): Option[String] =
    VersionOrder.pickBest(candidates.toList.map(v => v -> v), target)

  pureTest("a commit revision is told apart from a release") {
    // The 12-digit prefixes scip-go wrote for pflag and cobra's heads, and a full sha.
    expect(VersionOrder.isRevision("45c23e5380f6")) and
      expect(VersionOrder.isRevision("adbc8813901b")) and
      expect(VersionOrder.isRevision("45c23e5380f6004325d018c001c548012bec00aa")) and
      expect(!VersionOrder.isRevision("v1.0.9")) and
      expect(!VersionOrder.isRevision("go1.15")) and
      expect(!VersionOrder.isRevision("202301011200")) and
      expect(!VersionOrder.isRevision("cafe"))
  }

  pureTest("a release target keeps to releases at or below it, whatever a revision's digits") {
    // Ordered as tokens, `45c2…` (a number first) sorted above every `v` release and
    // `adbc…` (a letter first) below every one, so which revision a branch head happened
    // to have decided whether it was picked over a real release.
    expect.same(Some("v1.0.5"), pick("v1.0.9", "45c23e5380f6", "v1.0.5")) and
      expect.same(Some("v1.0.5"), pick("v1.0.9", "adbc8813901b", "v1.0.5"))
  }

  pureTest("a release target with no release at or below it takes the newest release") {
    expect.same(Some("v1.2.0"), pick("v1.0.9", "45c23e5380f6", "v1.1.0", "v1.2.0")) and
      expect.same(Some("v1.2.0"), pick("v1.0.9", "adbc8813901b", "v1.1.0", "v1.2.0"))
  }

  pureTest("a release target with only revisions takes the first, the newest snapshot") {
    expect.same(Some("adbc8813901b"), pick("v1.0.9", "adbc8813901b", "45c23e5380f6"))
  }

  pureTest("a revision target takes a revision, a branch head, over any release") {
    // A dependency on a pseudo-version is a dependency on unreleased code.
    expect.same(Some("adbc8813901b"), pick("45c23e5380f6", "v1.1.0", "adbc8813901b")) and
      expect.same(Some("v1.1.0"), pick("45c23e5380f6", "v1.0.9", "v1.1.0"))
  }

  pureTest("an unversioned target takes a revision, else the newest release") {
    expect.same(Some("45c23e5380f6"), pick(".", "v1.0.9", "45c23e5380f6")) and
      expect.same(Some("v1.1.0"), pick(".", "v1.0.9", "v1.1.0"))
  }

  pureTest("an unversioned candidate is taken only when nothing else is there") {
    expect.same(Some("v1.0.9"), pick("v1.0.5", ".", "v1.0.9")) and
      expect.same(Some("45c23e5380f6"), pick(".", ".", "45c23e5380f6")) and
      expect.same(Some("."), pick("v1.0.5", "."))
  }

  pureTest("Go's own versions order as releases") {
    // `go1.15` is the standard library's version as a `go` directive names it.
    expect.same(Some("go1.12"), pick("go1.15", "go1.12", "go1.22.3")) and
      expect.same(Some("v1.10.0"), pick("v1.11.0", "v1.9.0", "v1.10.0"))
  }
}
