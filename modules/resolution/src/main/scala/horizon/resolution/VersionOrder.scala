package horizon.resolution

/** Orders package version strings for spec §2 step 4's ranking rule: "highest version ≤
  * the requested one → else newest."
  *
  * This is deliberately not a full implementation of Maven's `ComparableVersion` — there
  * is no library offering that under the dependency rules (`Cellar` turned up nothing
  * dependency-free), and spec §1 means the inputs are never `SNAPSHOT` qualifiers or the
  * exotic corners of Maven's version grammar, only the released versions of internal
  * libraries and the JDK (`17`, `21`, ...). A version is split at `.`, `-`, `_` and at
  * every digit/non-digit boundary into a list of tokens; numeric tokens compare by
  * magnitude (so `10` > `2`), alphabetic tokens compare case-insensitively, and a numeric
  * token outranks an alphabetic one at the same position. That last rule is what gives
  * correct semver-ish precedence without naming qualifiers specially: running out of
  * tokens beats a trailing alphabetic one (`1.2.0` > `1.2.0-rc1`, a release beats its own
  * release-candidate), while a trailing nonzero numeric token beats running out
  * (`1.2.0.1` > `1.2.0`); running out and a trailing zero are equal (`1.2` == `1.2.0`).
  *
  * Two kinds of version string name no place in that order, and [[pickBest]] keeps them
  * out of it: a commit revision ([[isRevision]], scip-go's version for an untagged module
  * and for a dependency on a pseudo-version) and `.`, the version scip-go writes when it
  * has none. Ordered as tokens, a revision would land above or below every release
  * depending on whether its first hex digit is a number or a letter.
  */
object VersionOrder {

  given ordering: Ordering[String] = Ordering.fromLessThan((a, b) => compare(a, b) < 0)

  /** Negative if `a` precedes `b`, positive if it follows, zero if they are equivalent
    * once trailing zero components are ignored.
    */
  def compare(a: String, b: String): Int = compareTokens(tokenize(a), tokenize(b))

  /** Step 4's ranking rule, shared by `DefinitionResolution` and `DefinitionDataSource` so
    * it is written once: "highest version ≤ `target` → else newest." Generic over the
    * payload each caller ranks (`FoundDefinition`/`Found`) since only the version string
    * drives the comparison.
    *
    * Among releases (any version that is neither a [[isRevision revision]] nor `.`) that
    * rule is the whole of it. Revisions cannot be placed against a release or each other,
    * so `candidates` is taken newest first, and the first revision stands for them all:
    *
    *   - A release `target` takes the highest release at or below it, else the newest
    *     release, else the first revision. A release is an immutable version and a
    *     revision an unknown point, most often a branch head past every tag.
    *   - A revision or `.` `target` names a commit, or nothing, and no release can be
    *     compared with it. It takes the first revision (scip-go writes a pseudo-version's
    *     revision for a dependency on unreleased code), else the newest release.
    *   - A `.` candidate is taken only when nothing else is there.
    */
  def pickBest[A](candidates: List[(String, A)], target: String): Option[A] = {
    val releases      = candidates.filter { case (v, _) => isRelease(v) }
    val firstRevision = candidates.find { case (v, _) => isRevision(v) }
    val unversioned   = candidates.find { case (v, _) => v == Unversioned }
    val newest        = releases.maxByOption(_._1)(using ordering)
    val chosen        =
      if isRelease(target) then
        releases
          .filter { case (v, _) => compare(v, target) <= 0 }
          .maxByOption(_._1)(using ordering)
          .orElse(newest)
          .orElse(firstRevision)
      else firstRevision.orElse(newest)
    chosen.orElse(unversioned).map(_._2)
  }

  /** A commit, not a release: 12 to 40 lowercase hex digits, at least one of them a
    * letter. scip-go versions an untagged module by its commit's first 12 (`git rev-parse
    * HEAD`), and a dependency on a pseudo-version by the revision the pseudo-version ends
    * with. The letter keeps an all-digit timestamp version (`202301011200`) a release; a
    * revision without one (about one in three hundred) is then ordered as a number.
    */
  def isRevision(version: String): Boolean =
    version.length >= 12 && version.length <= 40 &&
      version.forall(c => (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) &&
      version.exists(c => c >= 'a' && c <= 'f')

  /** The version scip-go writes when it has none. */
  private val Unversioned: String = "."

  private def isRelease(version: String): Boolean =
    version != Unversioned && !isRevision(version)

  private enum Token {
    case Num(value: BigInt)
    case Alpha(value: String)
  }

  @annotation.tailrec
  private def compareTokens(xs: List[Token], ys: List[Token]): Int =
    (xs, ys) match {
      case (Nil, Nil)                  => 0
      case (Nil, Token.Alpha(_) :: _)  => 1
      case (Nil, Token.Num(n) :: rest) => if n == 0 then compareTokens(Nil, rest) else -1
      case (Token.Alpha(_) :: _, Nil)  => -1
      case (Token.Num(n) :: rest, Nil) => if n == 0 then compareTokens(rest, Nil) else 1
      case (x :: xs2, y :: ys2)        =>
        val c = (x, y) match {
          case (Token.Num(l), Token.Num(r))     => l.compare(r)
          case (Token.Alpha(l), Token.Alpha(r)) => l.compareToIgnoreCase(r)
          case (Token.Num(_), Token.Alpha(_))   => 1
          case (Token.Alpha(_), Token.Num(_))   => -1
        }
        if c != 0 then c else compareTokens(xs2, ys2)
    }

  // Precompiled once: `tokenize` runs on every pairwise comparison a sort/ranking step
  // makes, so recompiling these per call would be O(n log n) wasted regex compiles.
  private val boundary = "[.\\-_]".r
  // ASCII-only on purpose, and on both sides of the alternation: `run.head.isDigit` below
  // must agree with which branch matched, or a non-ASCII Unicode digit (matched into a
  // `\D`-style alpha run because it isn't an ASCII digit, but `Char.isDigit` sees it as a
  // digit anyway) parses as a number and blows up `BigInt(run)` with a NumberFormatException.
  private val digitRun = "[0-9]+|[^0-9]+".r

  private def tokenize(version: String): List[Token] =
    boundary
      .split(version)
      .iterator
      .filter(_.nonEmpty)
      .flatMap(splitDigitRuns)
      .toList

  private def splitDigitRuns(part: String): Iterator[Token] =
    digitRun
      .findAllIn(part)
      .map(run =>
        if run.head >= '0' && run.head <= '9' then Token.Num(BigInt(run)) else Token.Alpha(run)
      )
}
