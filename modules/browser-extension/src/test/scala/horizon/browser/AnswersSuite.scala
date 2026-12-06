package horizon.browser

import io.circe.parser.parse
import weaver.SimpleIOSuite

object AnswersSuite extends SimpleIOSuite {

  private def json(text: String) = parse(text).fold(throw _, identity)

  pureTest("the index keeps single-line tokens, once each, in order along the line") {
    val index = OccurrenceIndex.of(
      List(
        Range(3, 10, 3, 14),
        Range(3, 2, 3, 5),
        Range(3, 10, 3, 14), // a definition and a reference at one range
        Range(4, 0, 6, 1),   // spans lines: an enclosing range, not a token
        Range(5, 7, 5, 7)    // empty
      )
    )
    expect.all(
      index.onLine(3) == Vector(Span(3, 2, 5), Span(3, 10, 14)),
      index.onLine(4).isEmpty,
      index.onLine(5).isEmpty,
      index.size == 2
    )
  }

  pureTest("of nested tokens under the pointer, the innermost wins") {
    expect(
      OccurrenceIndex
        .narrowest(List(Span(0, 0, 20), Span(0, 4, 9), Span(0, 2, 12)))
        .contains(Span(0, 4, 9))
    )
  }

  pureTest(
    "a null repository or snapshot is an unindexed commit, a null document an unindexed file"
  ) {
    expect.all(
      Answers.indexing(json("""{"repository":null}""")) == Right(Indexing.CommitNotIndexed),
      Answers.indexing(json("""{"repository":{"snapshot":null}}""")) == Right(
        Indexing.CommitNotIndexed
      ),
      Answers.indexing(json("""{"repository":{"snapshot":{"commitSha":"c","document":null}}}""")) ==
        Right(Indexing.FileNotIndexed)
    )
  }

  pureTest("an indexed document's occurrences become its index") {
    val data = json(
      """{"repository":{"snapshot":{"commitSha":"c","document":{"occurrences":[
        |  {"range":{"startLine":1,"startCharacter":4,"endLine":1,"endCharacter":9}}
        |]}}}}""".stripMargin
    )
    expect(
      Answers.indexing(data) == Right(Indexing.Indexed(OccurrenceIndex.of(List(Range(1, 4, 1, 9)))))
    )
  }

  pureTest("definitions, hover and references are read from the document") {
    val location =
      """{"repoOwner":"org","repoName":"lib","path":"src/A.java","commitSha":"abc",
        | "range":{"startLine":9,"startCharacter":2,"endLine":9,"endCharacter":7}}""".stripMargin
    val data = json(
      s"""{"repository":{"snapshot":{"document":{
         |  "definition":[$location],
         |  "hover":{"displayName":"greet","signature":"void greet()","documentation":["Says hi."]},
         |  "references":{"totalCount":3,"nodes":[$location],
         |                "pageInfo":{"hasNextPage":true,"endCursor":"c1"}}
         |}}}}""".stripMargin
    )
    val expected = Location("org", "lib", "src/A.java", "abc", Range(9, 2, 9, 7))
    expect.all(
      Answers.definitions(data) == Right(List(expected)),
      Answers.hover(data) == Right(
        Some(Hover(Some("greet"), Some("void greet()"), List("Says hi.")))
      ),
      Answers.references(data) == Right(
        Some(References(3, List(expected), PageInfo(true, Some("c1"))))
      ),
      Answers.definitions(json("""{"repository":null}""")) == Right(Nil)
    )
  }

  pureTest("a location is its file at the indexed commit on GHE, line 1-based, segments encoded") {
    val location = Location("my org", "lib", "src/a b/A#.java", "abc", Range(9, 2, 9, 7))
    expect(
      location.url("https://ghe.example.com") ==
        "https://ghe.example.com/my%20org/lib/blob/abc/src/a%20b/A%23.java#L10"
    )
  }

  pureTest("the viewer's login, or nothing for an anonymous one") {
    expect.all(
      Answers.viewer(json("""{"viewer":{"login":"octo"}}""")).contains("octo"),
      Answers.viewer(json("""{"viewer":null}""")).isEmpty
    )
  }
}
