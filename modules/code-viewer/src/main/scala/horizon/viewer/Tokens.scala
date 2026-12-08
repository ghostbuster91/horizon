package horizon.viewer

/** A file's tokens by line, as the page draws them: what a pointer can rest on.
  *
  * Occurrences nest (a call inside an argument) and repeat (a definition and a reference
  * at one range), and a line can mark only one of any two that overlap. The narrower one
  * wins, as it is what a pointer over that spot is on. A range spanning lines is no token.
  */
object Tokens {

  def byLine(occurrences: List[Occurrence]): Map[Int, Vector[Token]] =
    occurrences
      .collect {
        case Occurrence(r) if r.startLine == r.endLine && r.endCharacter > r.startCharacter =>
          Token(r.startLine, r.startCharacter, r.endCharacter)
      }
      .distinct
      .groupBy(_.line)
      .view
      .mapValues(disjoint)
      .toMap

  /** The narrowest first, each kept unless it overlaps one already kept; then in order. */
  private def disjoint(tokens: List[Token]): Vector[Token] =
    tokens
      .sortBy(token => (token.length, token.start))
      .foldLeft(Vector.empty[Token]) { (kept, token) =>
        if kept.exists(other => token.start < other.end && other.start < token.end) then kept
        else kept :+ token
      }
      .sortBy(_.start)

  /** A line cut into plain text and tokens, in order, covering it exactly. Tokens past the
    * line's end (an index older than the text) are cut short or dropped.
    */
  def segments(text: String, tokens: Vector[Token]): List[Either[String, (Token, String)]] = {
    val (pieces, at) = tokens.foldLeft((List.empty[Either[String, (Token, String)]], 0)) {
      case ((pieces, at), token) =>
        val start = token.start.max(at).min(text.length)
        val end   = token.end.min(text.length)
        if end <= start then (pieces, at)
        else {
          val before = Option.when(start > at)(Left(text.substring(at, start)))
          (Right(token -> text.substring(start, end)) :: before.toList ::: pieces, end)
        }
    }
    val rest = Option.when(at < text.length)(Left(text.substring(at)))
    (rest.toList ::: pieces).reverse
  }

  /** A file's lines as a viewer shows them: split on `\n`, a `\r` before it dropped. */
  def lines(text: String): Vector[String] =
    text.split("\n", -1).toVector.map(_.stripSuffix("\r")) match {
      // A text ending in a newline has no line after it.
      case init :+ "" if init.nonEmpty => init
      case all                         => all
    }
}
