package horizon.scip.index

import scala.annotation.tailrec

/** Rewrites a document's range columns into UTF-16 code units, the unit Horizon stores
  * and serves (`ScipRange`), from the unit the indexer counted in.
  *
  * `Document.position_encoding` says which unit that was. scip-java never sets it, and
  * counts as javac does, in UTF-16 (notes §6). scip-go sets it to UTF-8 bytes: on a line
  * with a non-ASCII character before an occurrence, its columns are larger than the
  * UTF-16 ones, so a client would highlight the wrong span. UTF-32 (code points) is the
  * third unit SCIP defines, and is converted the same way.
  *
  * Converting needs the line's text, so a document without text keeps its columns as the
  * indexer wrote them. That is the document `horizon upload` could not find in the
  * checkout: it is stored without text, and a `missing_source_text` warning already says
  * so. Its columns are still right on every line that is ASCII up to them.
  */
private[index] object Utf16Columns {

  /** The unit a document's columns count, from `Document.position_encoding`. */
  enum Unit {

    /** UTF-16 code units, or unspecified (scip-java), which Horizon reads as UTF-16. */
    case Utf16

    /** Bytes of UTF-8 (scip-go). */
    case Utf8

    /** Code points. */
    case Utf32
  }

  object Unit {

    /** By number, as `scip.proto` numbers `PositionEncoding`; a number this reader does not
      * know is read as UTF-16, the unit Horizon assumed before any indexer said otherwise.
      */
    def fromWire(value: Int): Unit =
      value match {
        case 1 => Utf8
        case 3 => Utf32
        case _ => Utf16
      }
  }

  /** `document`'s occurrences with their ranges and enclosing ranges in UTF-16. Its
    * [[ScipDocument.rejected]] ranges are left as the index wrote them: they describe no
    * text, and are kept to show what the indexer wrote.
    */
  def convert(document: ScipDocument, unit: Unit): ScipDocument =
    (unit, document.text) match {
      case (Unit.Utf16, _) | (_, None) => document
      case (_, Some(text))             =>
        val lines   = text.split("\n", -1)
        val toUtf16 = range(lines, unit)
        document.copy(occurrences =
          document.occurrences.map(o =>
            o.copy(range = toUtf16(o.range), enclosingRange = o.enclosingRange.map(toUtf16))
          )
        )
    }

  private def range(lines: Array[String], unit: Unit)(r: ScipRange): ScipRange =
    r.copy(
      startCharacter = column(lines, r.startLine, r.startCharacter, unit),
      endCharacter = column(lines, r.endLine, r.endCharacter, unit)
    )

  /** The UTF-16 column `units` of `unit` into line `line`.
    *
    * A column in the middle of a character moves to that character's end. A column past
    * the end of the line, or on a line the text does not have, stays as far past the end
    * as it was: the reader keeps such ranges rather than judging them, and a conversion
    * should not be what makes one look valid.
    */
  private def column(lines: Array[String], line: Int, units: Int, unit: Unit): Int =
    if line < 0 || line >= lines.length || units <= 0 then units
    else {
      val text = lines(line)

      @tailrec
      def walk(index: Int, counted: Int): Int =
        if counted >= units then index
        else if index >= text.length then index + (units - counted)
        else {
          val codePoint = text.codePointAt(index)
          walk(index + Character.charCount(codePoint), counted + width(codePoint, unit))
        }

      walk(0, 0)
    }

  /** How many of `unit` one code point takes. A lone surrogate, which a Java string can
    * hold and UTF-8 cannot, counts as the three bytes of the replacement character that
    * an encoder writes in its place.
    */
  private def width(codePoint: Int, unit: Unit): Int =
    unit match {
      case Unit.Utf16 => Character.charCount(codePoint)
      case Unit.Utf32 => 1
      case Unit.Utf8  =>
        if codePoint < 0x80 then 1
        else if codePoint < 0x800 then 2
        else if codePoint < 0x10000 then 3
        else 4
    }
}
