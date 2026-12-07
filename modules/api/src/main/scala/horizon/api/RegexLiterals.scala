package horizon.api

import scala.annotation.tailrec

/** Extracts a sound over-approximation of required literal substrings from an RE2 regular
  * expression so Postgres's `pg_trgm` GIN index can narrow candidate `source_text_search`
  * rows before the API verifies exact matches with RE2J (ADR 0039).
  *
  * Soundness invariant: if a string matches `pattern` under RE2, it MUST satisfy the
  * returned [[LiteralPredicate]] case-insensitively. Any construct that cannot be reduced to
  * required literals (character classes, wildcards, optional quantifiers, large
  * alternations) collapses to [[LiteralPredicate.All]], which can only widen the candidate
  * set and never drop a true match.
  */
object RegexLiterals {

  /** Upper bound on `Or` branches retained in the SQL candidate predicate. An alternation
    * wider than this collapses to `All` rather than emitting an unwieldy SQL clause.
    */
  val MaxOrBranches: Int = 8

  /** Upper bound on total literal leaves in the SQL candidate predicate. */
  val MaxLiterals: Int = 16

  /** A boolean combination of case-insensitive literal substring requirements. */
  enum LiteralPredicate {
    case All
    case Lit(value: String)
    case And(terms: List[LiteralPredicate])
    case Or(branches: List[LiteralPredicate])
  }

  /** Whether Postgres `pg_trgm` `ILIKE '%...%'` can extract at least one selective trigram
    * from `literal`.
    *
    * `pg_trgm` only indexes alphanumeric word characters (`ISWORDCHR`) and pads word starts
    * and ends with spaces. Inside `%...%`:
    *   - Any contiguous run of 3+ alphanumeric characters yields at least one interior
    *     trigram (e.g. `foo`, `v12`).
    *   - A 2-character alphanumeric word bounded on at least one side by a non-alphanumeric
    *     character inside the literal (e.g. `/v1`, `v1/`, `.go`) yields a boundary trigram
    *     such as `" v1"` or `"v1 "`.
    *
    * Single-character words (e.g. `a.b`) only produce `"  a"` which matches almost every
    * file and are intentionally treated as non-selective.
    */
  def hasIndexableTrigram(literal: String): Boolean = {
    @tailrec
    def loop(index: Int, runStart: Int, runLen: Int): Boolean =
      if index >= literal.length then runLen >= 3 || (runLen == 2 && runStart > 0)
      else if isAsciiAlnum(literal.charAt(index)) then {
        val nextLen = runLen + 1
        if nextLen >= 3 then true
        else loop(index + 1, if runLen == 0 then index else runStart, nextLen)
      } else {
        // Non-alnum right boundary: a 2-char run ending here has a known right boundary
        // (and possibly left boundary too), so pg_trgm extracts a 2-char boundary trigram.
        if runLen >= 2 then true
        else loop(index + 1, index + 1, 0)
      }

    loop(0, 0, 0)
  }

  /** Extracts a simplified, trigram-indexable [[LiteralPredicate]] from an RE2 regex. */
  def extract(pattern: String): LiteralPredicate = {
    val (parsed, _) = parseAlternation(pattern, 0)
    val pruned      = pruneNonTrigrams(parsed)
    capLiterals(pruned)
  }

  /** Internal AST carrying adjacency information so adjacent literal atoms coalesce before
    * being converted into [[LiteralPredicate]].
    */
  private enum Piece {
    case Exact(text: String)
    case Prefix(text: String) // Adjacent to preceding Exact, breaks after (e.g. `x+`)
    case Break                // Breaks adjacency (e.g. `.`, `[a-z]`, `x?`)
    case Group(pred: LiteralPredicate)
  }

  private def parseAlternation(s: String, start: Int): (LiteralPredicate, Int) = {
    @tailrec
    def loop(pos: Int, acc: List[LiteralPredicate]): (List[LiteralPredicate], Int) = {
      val (branch, nextPos) = parseConcat(s, pos)
      if nextPos < s.length && s.charAt(nextPos) == '|' then loop(nextPos + 1, branch :: acc)
      else ((branch :: acc).reverse, nextPos)
    }

    val (branches, endPos) = loop(start, Nil)
    branches match {
      case Nil           => (LiteralPredicate.All, endPos)
      case single :: Nil => (single, endPos)
      case many          => (simplifyOr(many), endPos)
    }
  }

  private def parseConcat(s: String, start: Int): (LiteralPredicate, Int) = {
    @tailrec
    def loop(pos: Int, acc: List[Piece]): (List[Piece], Int) =
      if pos >= s.length || s.charAt(pos) == '|' || s.charAt(pos) == ')' then (acc.reverse, pos)
      else {
        val (pieces, nextPos) = parseFactor(s, pos)
        loop(nextPos, pieces.reverse ++ acc)
      }

    val (pieces, endPos) = loop(start, Nil)
    (coalesce(pieces), endPos)
  }

  private def parseFactor(s: String, start: Int): (List[Piece], Int) = {
    val (atomPieces, afterAtom) = parseAtom(s, start)
    val (quant, afterQuant)     = parseQuantifier(s, afterAtom)
    val result                  = applyQuantifier(atomPieces, quant)
    (result, afterQuant)
  }

  private enum Quantifier {
    case One
    case Optional           // ?, *, {0}, {0,n}
    case ExactCount(n: Int) // {n}
    case AtLeast(min: Int)  // +, {m,}, {m,n} with m >= 1
  }

  private def applyQuantifier(pieces: List[Piece], quant: Quantifier): List[Piece] =
    quant match {
      case Quantifier.One      => pieces
      case Quantifier.Optional =>
        // If `pieces` came from `\Qabc\E?`, RE2 applies `?` only to the final char `c`;
        // `ab` remains exact. Splitting a multi-char Exact protects against false negatives
        // while keeping the prefix.
        pieces match {
          case List(Piece.Exact(text)) if text.length > 1 =>
            List(Piece.Exact(text.dropRight(1)), Piece.Break)
          case _ => List(Piece.Break)
        }
      case Quantifier.ExactCount(n) =>
        pieces match {
          case List(Piece.Exact(text)) if text.length == 1 && n <= 16 =>
            List(Piece.Exact(text * n))
          case List(Piece.Exact(text)) if text.length > 1 && n <= 16 =>
            // Quantifier on `\Qabc\E{n}` applies to the final char.
            List(Piece.Exact(text.dropRight(1) + text.takeRight(1) * n))
          case List(Piece.Group(LiteralPredicate.Lit(text))) if text.length * n <= 64 =>
            List(Piece.Exact(text * n))
          case other => other :+ Piece.Break
        }
      case Quantifier.AtLeast(min) =>
        pieces match {
          case List(Piece.Exact(text)) if text.length == 1 =>
            val reps = math.min(min, 16)
            List(Piece.Prefix(text * reps))
          case List(Piece.Exact(text)) if text.length > 1 =>
            val reps = math.min(min, 16)
            List(Piece.Prefix(text.dropRight(1) + text.takeRight(1) * reps))
          case List(Piece.Group(LiteralPredicate.Lit(text))) =>
            val reps     = math.min(min, 16)
            val repeated =
              if text.length * reps <= 64 then text * reps else text
            List(Piece.Prefix(repeated))
          case other => other :+ Piece.Break
        }
    }

  private def parseAtom(s: String, pos: Int): (List[Piece], Int) =
    s.charAt(pos) match {
      case '('             => parseGroup(s, pos + 1)
      case '['             => parseCharClass(s, pos + 1)
      case '\\'            => parseEscape(s, pos + 1)
      case '.' | '^' | '$' => (List(Piece.Break), pos + 1)
      case c               => (List(Piece.Exact(c.toString)), pos + 1)
    }

  private def parseGroup(s: String, start: Int): (List[Piece], Int) =
    if start < s.length && s.charAt(start) == '?' then {
      // Non-capturing `(?:...)`, named `(?P<name>...)`, flag group `(?i:...)`, or
      // standalone flags `(?i)`.
      val p = start + 1
      if p < s.length && s.charAt(p) == ':' then finishGroup(s, p + 1)
      else if p + 1 < s.length && s.charAt(p) == 'P' && s.charAt(p + 1) == '<' then {
        val close = s.indexOf('>', p + 2)
        if close < 0 then (List(Piece.Break), s.length)
        else finishGroup(s, close + 1)
      } else {
        // Inline flags: `(?imsU-imsU)` or `(?imsU-imsU:...)`
        @tailrec
        def scanFlags(i: Int): Int =
          if i < s.length && "imsU-".indexOf(s.charAt(i)) >= 0 then scanFlags(i + 1)
          else i

        val afterFlags = scanFlags(p)
        if afterFlags < s.length && s.charAt(afterFlags) == ')' then
          // Standalone flag toggle consumes no characters and does not break literals.
          (Nil, afterFlags + 1)
        else if afterFlags < s.length && s.charAt(afterFlags) == ':' then
          finishGroup(s, afterFlags + 1)
        else {
          // Unrecognized `(?...)` construct — skip to matching `)` conservatively.
          val (_, endPos) = parseAlternation(s, afterFlags)
          val closed      =
            if endPos < s.length && s.charAt(endPos) == ')' then endPos + 1 else endPos
          (List(Piece.Break), closed)
        }
      }
    } else finishGroup(s, start)

  private def finishGroup(s: String, bodyStart: Int): (List[Piece], Int) = {
    val (inner, endPos) = parseAlternation(s, bodyStart)
    val closed          = if endPos < s.length && s.charAt(endPos) == ')' then endPos + 1 else endPos
    val piece           = inner match {
      case LiteralPredicate.All   => Piece.Break
      case pred: LiteralPredicate => Piece.Group(pred)
    }
    (List(piece), closed)
  }

  private def parseCharClass(s: String, start: Int): (List[Piece], Int) = {
    // Handle optional `^`, literal leading `]`, escapes, and POSIX `[:...:]` inside `[...]`.
    val negated = start < s.length && s.charAt(start) == '^'
    val first   = if negated then start + 1 else start

    @tailrec
    def scan(i: Int, isFirst: Boolean): Int =
      if i >= s.length then s.length
      else {
        val c = s.charAt(i)
        if c == ']' && !isFirst then i + 1
        else if c == '\\' && i + 1 < s.length then scan(i + 2, isFirst = false)
        else if c == '[' && i + 1 < s.length && s.charAt(i + 1) == ':' then {
          val close = s.indexOf(":]", i + 2)
          if close < 0 then scan(i + 2, isFirst = false)
          else scan(close + 2, isFirst = false)
        } else scan(i + 1, isFirst = false)
      }

    val end = scan(first, isFirst = true)
    // Single-character positive class like `[.]` or `[-]` is a common idiom for escaping.
    if !negated && end == first + 2 && s.charAt(end - 1) == ']' then {
      val ch = s.charAt(first)
      if ch != '\\' then (List(Piece.Exact(ch.toString)), end)
      else (List(Piece.Break), end)
    } else (List(Piece.Break), end)
  }

  private def parseEscape(s: String, pos: Int): (List[Piece], Int) =
    if pos >= s.length then (List(Piece.Break), pos)
    else
      s.charAt(pos) match {
        case 'Q' =>
          val endQuote = s.indexOf("\\E", pos + 1)
          if endQuote < 0 then (List(Piece.Exact(s.substring(pos + 1))), s.length)
          else {
            val lit = s.substring(pos + 1, endQuote)
            val p   = if lit.isEmpty then Nil else List(Piece.Exact(lit))
            (p, endQuote + 2)
          }
        case 'd' | 'D' | 'w' | 'W' | 's' | 'S' | 'b' | 'B' | 'A' | 'z' | 'C' =>
          (List(Piece.Break), pos + 1)
        case 'p' | 'P' =>
          if pos + 1 < s.length && s.charAt(pos + 1) == '{' then {
            val close = s.indexOf('}', pos + 2)
            (List(Piece.Break), if close < 0 then s.length else close + 1)
          } else (List(Piece.Break), math.min(pos + 2, s.length))
        case 'x' =>
          if pos + 1 < s.length && s.charAt(pos + 1) == '{' then {
            val close = s.indexOf('}', pos + 2)
            (List(Piece.Break), if close < 0 then s.length else close + 1)
          } else (List(Piece.Break), math.min(pos + 3, s.length))
        case 't'                       => (List(Piece.Exact("\t")), pos + 1)
        case 'n'                       => (List(Piece.Exact("\n")), pos + 1)
        case 'r'                       => (List(Piece.Exact("\r")), pos + 1)
        case 'f'                       => (List(Piece.Exact("\f")), pos + 1)
        case 'v'                       => (List(Piece.Exact("\u000b")), pos + 1)
        case 'a'                       => (List(Piece.Exact("\u0007")), pos + 1)
        case c if c >= '0' && c <= '7' =>
          // Octal escape: consume up to 3 octal digits conservatively as Break.
          @tailrec
          def scanOct(i: Int, count: Int): Int =
            if count < 3 && i < s.length && s.charAt(i) >= '0' && s.charAt(i) <= '7' then
              scanOct(i + 1, count + 1)
            else i
          (List(Piece.Break), scanOct(pos, 0))
        case c if !c.isLetterOrDigit =>
          (List(Piece.Exact(c.toString)), pos + 1)
        case _ =>
          (List(Piece.Break), pos + 1)
      }

  private def parseQuantifier(s: String, pos: Int): (Quantifier, Int) =
    if pos >= s.length then (Quantifier.One, pos)
    else {
      def skipLazy(i: Int): Int =
        if i < s.length && s.charAt(i) == '?' then i + 1 else i

      s.charAt(pos) match {
        case '*' | '?' => (Quantifier.Optional, skipLazy(pos + 1))
        case '+'       => (Quantifier.AtLeast(1), skipLazy(pos + 1))
        case '{'       =>
          parseBracedQuantifier(s, pos + 1) match {
            case Some((quant, end)) => (quant, skipLazy(end))
            case None               => (Quantifier.One, pos)
          }
        case _ => (Quantifier.One, pos)
      }
    }

  private def parseBracedQuantifier(s: String, start: Int): Option[(Quantifier, Int)] = {
    @tailrec
    def readDigits(i: Int, acc: Int, seen: Boolean): (Int, Boolean, Int) =
      if i < s.length && s.charAt(i).isDigit then {
        val next = math.min(100000, acc * 10 + (s.charAt(i) - '0'))
        readDigits(i + 1, next, seen = true)
      } else (acc, seen, i)

    val (min, hasMin, afterMin) = readDigits(start, 0, seen = false)
    if !hasMin || afterMin >= s.length then None
    else
      s.charAt(afterMin) match {
        case '}' =>
          val q = if min == 0 then Quantifier.Optional else Quantifier.ExactCount(min)
          Some((q, afterMin + 1))
        case ',' =>
          val (max, hasMax, afterMax) = readDigits(afterMin + 1, 0, seen = false)
          if afterMax < s.length && s.charAt(afterMax) == '}' then {
            val q =
              if min == 0 then Quantifier.Optional
              else if hasMax && max == min then Quantifier.ExactCount(min)
              else Quantifier.AtLeast(min)
            Some((q, afterMax + 1))
          } else None
        case _ => None
      }
  }

  private def coalesce(pieces: List[Piece]): LiteralPredicate = {
    @tailrec
    def loop(
        remaining: List[Piece],
        current: String,
        terms: List[LiteralPredicate]
    ): List[LiteralPredicate] = {
      def flush(ts: List[LiteralPredicate]): List[LiteralPredicate] =
        if current.isEmpty then ts else LiteralPredicate.Lit(current) :: ts

      remaining match {
        case Nil                       => flush(terms).reverse
        case Piece.Exact(text) :: tail =>
          loop(tail, current + text, terms)
        case Piece.Prefix(text) :: tail =>
          val combined = current + text
          val next     = if combined.isEmpty then terms else LiteralPredicate.Lit(combined) :: terms
          loop(tail, "", next)
        case Piece.Break :: tail =>
          loop(tail, "", flush(terms))
        case Piece.Group(LiteralPredicate.Lit(text)) :: tail =>
          // A single-literal group like `(foo)` is contiguous with adjacent literals.
          loop(tail, current + text, terms)
        case Piece.Group(pred) :: tail =>
          loop(tail, "", pred :: flush(terms))
      }
    }

    simplifyAnd(loop(pieces, "", Nil))
  }

  private def simplifyAnd(terms: List[LiteralPredicate]): LiteralPredicate = {
    val flat = terms.flatMap {
      case LiteralPredicate.All      => Nil
      case LiteralPredicate.And(sub) => sub
      case other                     => List(other)
    }.distinct
    flat match {
      case Nil           => LiteralPredicate.All
      case single :: Nil => single
      case many          => LiteralPredicate.And(many)
    }
  }

  private def simplifyOr(branches: List[LiteralPredicate]): LiteralPredicate = {
    val flat = branches.flatMap {
      case LiteralPredicate.Or(sub) => sub
      case other                    => List(other)
    }.distinct
    if flat.isEmpty || flat.contains(LiteralPredicate.All) || flat.size > MaxOrBranches then
      LiteralPredicate.All
    else
      flat match {
        case single :: Nil => single
        case many          => LiteralPredicate.Or(many)
      }
  }

  private def pruneNonTrigrams(pred: LiteralPredicate): LiteralPredicate =
    pred match {
      case LiteralPredicate.All              => LiteralPredicate.All
      case lit @ LiteralPredicate.Lit(value) =>
        if hasIndexableTrigram(value) then lit else LiteralPredicate.All
      case LiteralPredicate.And(terms) =>
        simplifyAnd(terms.map(pruneNonTrigrams))
      case LiteralPredicate.Or(branches) =>
        simplifyOr(branches.map(pruneNonTrigrams))
    }

  /** Caps the total number of literal leaves to [[MaxLiterals]] so pathological regexes
    * cannot produce huge SQL statements. Dropping a conjunct in an `And` or collapsing an
    * `Or` to `All` always preserves soundness.
    */
  private def capLiterals(pred: LiteralPredicate): LiteralPredicate = {
    def count(p: LiteralPredicate): Int = p match {
      case LiteralPredicate.All          => 0
      case LiteralPredicate.Lit(_)       => 1
      case LiteralPredicate.And(terms)   => terms.map(count).sum
      case LiteralPredicate.Or(branches) => branches.map(count).sum
    }

    if count(pred) <= MaxLiterals then pred
    else
      pred match {
        case LiteralPredicate.And(terms) =>
          // Prefer longer literals (more selective trigrams) up to the cap.
          val sorted = terms.sortBy {
            case LiteralPredicate.Lit(v) => -v.length
            case other                   => count(other)
          }
          @tailrec
          def takeWithin(
              rem: List[LiteralPredicate],
              budget: Int,
              acc: List[LiteralPredicate]
          ): List[LiteralPredicate] =
            rem match {
              case Nil          => acc.reverse
              case head :: tail =>
                val c = count(head)
                if c <= budget then takeWithin(tail, budget - c, head :: acc)
                else takeWithin(tail, budget, acc)
            }
          simplifyAnd(takeWithin(sorted, MaxLiterals, Nil))
        case _ =>
          LiteralPredicate.All
      }
  }

  private def isAsciiAlnum(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
}
