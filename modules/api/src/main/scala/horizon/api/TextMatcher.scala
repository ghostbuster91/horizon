package horizon.api

import scala.annotation.tailrec

import com.google.re2j.{Pattern, PatternSyntaxException}

/** Pure exact and RE2-regex text matching + line/column/snippet extraction for cross-repo
  * text search (ADR 0039).
  *
  * Line and column numbers are 0-based (Horizon's GraphQL convention; `AgentTools` converts
  * them to 1-based for MCP).
  */
sealed trait TextMatcher {

  /** Finds up to `maxMatches` matches in `text`, reporting whether more existed. */
  def findMatches(text: String, maxMatches: Int): TextMatcher.FileMatches
}

object TextMatcher {

  /** Upper bound on a regex pattern's length. */
  val MaxRegexLength: Int = 500

  /** Upper bound on RE2J's compiled NFA program size, preventing pathological nested
    * counted repetitions (e.g. `a{100}{100}`) from allocating huge state machines.
    */
  val MaxRegexProgramSize: Int = 1000

  /** Maximum characters in a returned snippet line; longer lines (e.g. minified JSON/JS)
    * are windowed around the match column so a single hit cannot bloat a response.
    */
  val MaxSnippetLength: Int = 240

  /** 0-based line and column of one match, plus the bounded matching line text. */
  final case class LineMatch(line: Int, column: Int, snippet: String)

  final case class FileMatches(matches: List[LineMatch], hasMore: Boolean)

  /** Literal substring matcher (exact or Unicode case-insensitive via `regionMatches`). */
  def literal(query: String, caseSensitive: Boolean): TextMatcher =
    new LiteralMatcher(query, caseSensitive)

  /** Linear-time RE2 regex matcher (`MULTILINE` enabled so `^` and `$` match line bounds). */
  def regex(pattern: String, caseSensitive: Boolean): Either[String, TextMatcher] =
    if pattern.length > MaxRegexLength then
      Left(s"regex is too long (${pattern.length} characters; max $MaxRegexLength)")
    else {
      val flags = Pattern.MULTILINE | (if caseSensitive then 0 else Pattern.CASE_INSENSITIVE)
      try {
        val compiled = Pattern.compile(pattern, flags)
        if compiled.programSize() > MaxRegexProgramSize then
          Left(
            s"regex is too complex (program size ${compiled.programSize()}; max $MaxRegexProgramSize)"
          )
        else Right(new RegexMatcher(compiled))
      } catch {
        case err: PatternSyntaxException =>
          Left(s"invalid regular expression: ${err.getDescription}")
      }
    }

  private final class LiteralMatcher(query: String, caseSensitive: Boolean) extends TextMatcher {
    override def findMatches(text: String, maxMatches: Int): FileMatches =
      if query.isEmpty || text.isEmpty || maxMatches <= 0 then FileMatches(Nil, hasMore = false)
      else {
        val step = query.length
        val cap  = maxMatches + 1

        @tailrec
        def scan(from: Int, offsets: List[Int], found: Int): (List[Int], Boolean) =
          if found >= cap then (offsets.tail.reverse, true)
          else {
            val idx = indexOf(text, query, from, caseSensitive)
            if idx < 0 then (offsets.reverse, false)
            else scan(idx + step, idx :: offsets, found + 1)
          }

        val (offsets, hasMore) = scan(0, Nil, 0)
        if offsets.isEmpty then FileMatches(Nil, hasMore = false)
        else {
          val lines = LineIndex.of(text)
          FileMatches(offsets.map(lines.matchAt), hasMore)
        }
      }
  }

  private final class RegexMatcher(compiled: Pattern) extends TextMatcher {
    override def findMatches(text: String, maxMatches: Int): FileMatches =
      if text.isEmpty || maxMatches <= 0 then FileMatches(Nil, hasMore = false)
      else {
        val matcher = compiled.matcher(text)
        val cap     = maxMatches + 1

        @tailrec
        def scan(from: Int, offsets: List[Int], found: Int): (List[Int], Boolean) =
          if found >= cap then (offsets.tail.reverse, true)
          else if from > text.length then (offsets.reverse, false)
          else if !matcher.find(from) then (offsets.reverse, false)
          else {
            val start = matcher.start()
            val end   = matcher.end()
            // Guard against zero-length matches so matching always makes forward progress.
            val next = if end > start then end else start + 1
            scan(next, start :: offsets, found + 1)
          }

        val (offsets, hasMore) = scan(0, Nil, 0)
        if offsets.isEmpty then FileMatches(Nil, hasMore = false)
        else {
          val lines = LineIndex.of(text)
          FileMatches(offsets.map(lines.matchAt), hasMore)
        }
      }
  }

  private def indexOf(
      haystack: String,
      needle: String,
      from: Int,
      caseSensitive: Boolean
  ): Int =
    if caseSensitive then haystack.indexOf(needle, from)
    else {
      val limit = haystack.length - needle.length
      @tailrec
      def loop(i: Int): Int =
        if i > limit then -1
        else if haystack.regionMatches(true, i, needle, 0, needle.length) then i
        else loop(i + 1)

      loop(math.max(0, from))
    }

  /** Precomputed line start offsets for a single matched file, allowing O(log lines) lookup
    * of 0-based `(line, column)` and bounded snippet extraction.
    */
  private final class LineIndex private (text: String, starts: Vector[Int]) {

    def matchAt(offset: Int): LineMatch = {
      val lineIdx   = lineOf(offset)
      val lineStart = starts(lineIdx)
      val lineEnd   = lineEndExclusive(lineIdx)
      val col       = offset - lineStart
      val rawLine   = text.substring(lineStart, lineEnd)
      LineMatch(lineIdx, col, boundSnippet(rawLine, col))
    }

    private def lineOf(offset: Int): Int = {
      @tailrec
      def search(lo: Int, hi: Int): Int =
        if lo >= hi then lo
        else {
          val mid = lo + (hi - lo + 1) / 2
          if starts(mid) <= offset then search(mid, hi)
          else search(lo, mid - 1)
        }

      search(0, starts.size - 1)
    }

    private def lineEndExclusive(lineIdx: Int): Int = {
      val rawEnd =
        if lineIdx + 1 < starts.size then starts(lineIdx + 1) - 1
        else text.length
      if rawEnd > starts(lineIdx) && text.charAt(rawEnd - 1) == '\r' then rawEnd - 1
      else rawEnd
    }
  }

  private object LineIndex {
    def of(text: String): LineIndex = {
      @tailrec
      def loop(from: Int, acc: Vector[Int]): Vector[Int] = {
        val nl = text.indexOf('\n', from)
        if nl < 0 || nl + 1 >= text.length then acc
        else loop(nl + 1, acc :+ (nl + 1))
      }

      new LineIndex(text, loop(0, Vector(0)))
    }
  }

  private def boundSnippet(line: String, column: Int): String =
    if line.length <= MaxSnippetLength then line
    else {
      val before = 80
      val start  = math.max(0, math.min(column - before, line.length - MaxSnippetLength))
      val end    = math.min(line.length, start + MaxSnippetLength)
      val prefix = if start > 0 then "…" else ""
      val suffix = if end < line.length then "…" else ""
      s"$prefix${line.substring(start, end)}$suffix"
    }
}
