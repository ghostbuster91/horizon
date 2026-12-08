package horizon.scip.index

import scala.jdk.CollectionConverters.*

import org.scip_code.scip as wire
import weaver.SimpleIOSuite

import horizon.scip.{Descriptor, ScipSymbol}

/** scip-go counts columns in bytes of UTF-8, and says so in `position_encoding`; Horizon
  * stores and serves UTF-16 code units. The fixture is scip-go's real index of a Go file
  * whose names, strings and comments are not ASCII, and the file's own text is the oracle:
  * every occurrence of a name must cover exactly that name.
  */
object Utf16ColumnsSuite extends SimpleIOSuite {

  private val raw: wire.Document =
    wire.Index.parseFrom(Fixtures.bytes(Fixtures.GoUnicode)).getDocuments(0)

  private val lines: Array[String] = Fixtures.goUnicodeSource.split("\n", -1)

  /** Every occurrence of a symbol that names something written in the file, with that
    * name: the package clause's symbol names an import path, so it is left out.
    */
  private def named(document: ScipDocument): Vector[(ScipOccurrence, String)] =
    document.occurrences.flatMap { occurrence =>
      ScipSymbol
        .parse(occurrence.symbol)
        .toOption
        .collect { case g: ScipSymbol.Global => g }
        .flatMap {
          _.descriptorList.toOption
            .flatMap(_.lastOption)
            .filter(_.kind != Descriptor.Kind.Package)
            .map(d => occurrence -> d.name)
        }
    }

  private def covered(r: ScipRange): String =
    lines(r.startLine).substring(r.startCharacter, r.endCharacter)

  pureTest("scip-go names its unit: bytes of UTF-8") {
    expect.same(wire.PositionEncoding.UTF8CodeUnitOffsetFromLineStart, raw.getPositionEncoding) and
      expect.same("go", raw.getLanguage) and
      expect(raw.getText.isEmpty)
  }

  pureTest("with the text filled in, every occurrence covers its own name in UTF-16") {
    val document    = Fixtures.goUnicodeFilled.documents.head
    val occurrences = named(document)
    val nonAscii    = occurrences.filter((_, name) => name.exists(_ > 0x7f))
    expect(occurrences.sizeIs >= 10) and
      expect(nonAscii.sizeIs >= 5) and
      expect.same(occurrences.map(_._2), occurrences.map((o, _) => covered(o.range)))
  }

  pureTest("the conversion moves exactly the columns after a non-ASCII character") {
    // The occurrence of `Zażółć` after `"🙂"` is where every unit differs: the emoji is
    // four bytes and two UTF-16 units, and the name itself is ten bytes and six units.
    val filled  = named(Fixtures.goUnicodeFilled.documents.head)
    val asIs    = named(Fixtures.readAll(Fixtures.GoUnicode).documents.head)
    val emoji   = lines.indexWhere(_.contains("🙂"))
    val after   = filled.collect { case (o, "Zażółć") if o.range.startLine == emoji => o.range }
    val written = asIs.collect { case (o, "Zażółć") if o.range.startLine == emoji => o.range }
    val prefix  = lines(emoji).take(lines(emoji).indexOf("Zażółć"))
    val moved   = filled.map(_._1.range).zip(asIs.map(_._1.range)).count(_ != _)
    expect.same(Vector(ScipRange(emoji, prefix.length, emoji, prefix.length + 6)), after) and
      expect.same(
        Vector(
          ScipRange(
            emoji,
            prefix.getBytes("UTF-8").length,
            emoji,
            prefix.getBytes("UTF-8").length + 10
          )
        ),
        written
      ) and
      expect(moved > 0) and
      expect(moved < filled.size)
  }

  pureTest("enclosing ranges are converted too") {
    val document = Fixtures.goUnicodeFilled.documents.head
    val ends     = document.occurrences
      .flatMap(_.enclosingRange)
      .map(r => lines(r.endLine).length -> r.endCharacter)
    // Each top-level declaration here ends its line, so its enclosing range must end at
    // the line's length in UTF-16, not in bytes.
    expect(ends.nonEmpty) and expect(ends.forall((length, end) => end <= length)) and
      expect(ends.exists((length, end) => length == end))
  }

  pureTest("without text the columns are left as the indexer wrote them") {
    val document   = Fixtures.readAll(Fixtures.GoUnicode).documents.head
    val wireRanges = raw.getOccurrencesList.asScala.toVector.map { o =>
      if (o.hasSingleLineRange) {
        val r = o.getSingleLineRange
        ScipRange(r.getLine, r.getStartCharacter, r.getLine, r.getEndCharacter)
      } else {
        val r = o.getMultiLineRange
        ScipRange(r.getStartLine, r.getStartCharacter, r.getEndLine, r.getEndCharacter)
      }
    }
    expect(document.text.isEmpty) and expect.same(wireRanges, document.occurrences.map(_.range))
  }

  // --- the conversion's own edges --------------------------------------------------

  private def one(text: String, r: ScipRange, unit: Utf16Columns.Unit): ScipRange =
    Utf16Columns
      .convert(
        ScipDocument(
          "f",
          None,
          Vector(ScipOccurrence(r, "local 0", 0, None)),
          Vector.empty,
          Some(text)
        ),
        unit
      )
      .occurrences
      .head
      .range

  pureTest("a column inside a character moves to that character's end") {
    // `ż` is two bytes; byte 2 is its middle.
    expect.same(ScipRange(0, 2, 0, 2), one("aż", ScipRange(0, 2, 0, 2), Utf16Columns.Unit.Utf8))
  }

  pureTest("a column past the end of its line stays as far past it") {
    expect.same(ScipRange(0, 1, 0, 3), one("ż", ScipRange(0, 2, 0, 4), Utf16Columns.Unit.Utf8)) and
      expect.same(ScipRange(5, 1, 5, 2), one("ż", ScipRange(5, 1, 5, 2), Utf16Columns.Unit.Utf8))
  }

  pureTest("code points count a character outside the BMP once, UTF-16 twice") {
    expect.same(ScipRange(0, 2, 0, 3), one("🙂x", ScipRange(0, 1, 0, 2), Utf16Columns.Unit.Utf32))
  }

  pureTest("an unspecified or UTF-16 unit is left alone") {
    expect.same(
      ScipRange(0, 2, 0, 3),
      one("ż🙂x", ScipRange(0, 2, 0, 3), Utf16Columns.Unit.fromWire(0))
    ) and
      expect.same(
        ScipRange(0, 2, 0, 3),
        one("ż🙂x", ScipRange(0, 2, 0, 3), Utf16Columns.Unit.fromWire(2))
      )
  }
}
