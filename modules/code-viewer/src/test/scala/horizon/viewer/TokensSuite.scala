package horizon.viewer

import weaver.FunSuite

object TokensSuite extends FunSuite {

  private def occurrence(line: Int, start: Int, end: Int): Occurrence =
    Occurrence(Range(line, start, line, end))

  test("of tokens that overlap, the narrowest is kept; repeats and multi-line ranges go") {
    val tokens = Tokens.byLine(
      List(
        occurrence(0, 0, 20),
        occurrence(0, 4, 9),
        occurrence(0, 4, 9),
        occurrence(0, 12, 15),
        Occurrence(Range(1, 0, 3, 1)),
        occurrence(2, 5, 5)
      )
    )
    expect.same(Map(0 -> Vector(Token(0, 4, 9), Token(0, 12, 15))), tokens)
  }

  test("a line is cut into text and tokens that cover it exactly") {
    val text = "val greeting = greet(name)"
    val cut  = Tokens.segments(text, Vector(Token(0, 4, 12), Token(0, 15, 20)))
    expect.same(
      List(
        Left("val "),
        Right(Token(0, 4, 12) -> "greeting"),
        Left(" = "),
        Right(Token(0, 15, 20) -> "greet"),
        Left("(name)")
      ),
      cut
    ) and expect.same(text, cut.map(_.fold(identity, _._2)).mkString)
  }

  test("a token past the line's end is cut short, or dropped") {
    expect.same(
      List(Left("ab"), Right(Token(0, 2, 9) -> "cd")),
      Tokens.segments("abcd", Vector(Token(0, 2, 9), Token(0, 6, 8)))
    )
  }

  test("lines split on \\n, a \\r before it dropped, with no line after a final newline") {
    expect.same(Vector("a", "b", ""), Tokens.lines("a\r\nb\n\n")) and
      expect.same(Vector(""), Tokens.lines(""))
  }
}
