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
  */
object VersionOrder {

  given ordering: Ordering[String] = Ordering.fromLessThan((a, b) => compare(a, b) < 0)

  /** Negative if `a` precedes `b`, positive if it follows, zero if they are equivalent
    * once trailing zero components are ignored.
    */
  def compare(a: String, b: String): Int = compareTokens(tokenize(a), tokenize(b))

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

  private val boundary = "[.\\-_]"

  private def tokenize(version: String): List[Token] =
    version
      .split(boundary)
      .iterator
      .filter(_.nonEmpty)
      .flatMap(splitDigitRuns)
      .toList

  private def splitDigitRuns(part: String): Iterator[Token] =
    "\\d+|\\D+".r
      .findAllIn(part)
      .map(run => if run.head.isDigit then Token.Num(BigInt(run)) else Token.Alpha(run))
}
