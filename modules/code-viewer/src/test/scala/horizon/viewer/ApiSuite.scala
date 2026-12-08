package horizon.viewer

import io.circe.parser.parse
import weaver.FunSuite

import horizon.queries.BrowserQueries

object ApiSuite extends FunSuite {

  private def json(text: String) = parse(text).fold(failure => throw failure, identity)

  test("a file Horizon has is read whole; a null anywhere on the way is no file") {
    val data = json(
      """{"repository":{"snapshot":{"commitSha":"abc","ref":"refs/heads/main",
        |  "document":{"language":"java","text":"class A {}\n","tracked":false,"hostUrl":null,
        |    "occurrences":[{"range":{"startLine":0,"startCharacter":6,"endLine":0,"endCharacter":7}}]}}}}""".stripMargin
    )
    expect.same(
      Right(
        Some(
          File(
            "abc",
            Some("refs/heads/main"),
            Some("java"),
            "class A {}\n",
            Some(false),
            None,
            List(Occurrence(Range(0, 6, 0, 7)))
          )
        )
      ),
      Api.file(data)
    ) and
      expect.same(Right(None), Api.file(json("""{"repository":null}"""))) and
      expect.same(
        Right(None),
        Api.file(
          json("""{"repository":{"snapshot":{"commitSha":"abc","ref":null,"document":null}}}""")
        )
      )
  }

  test("the viewer starts only when the api has every query it sends") {
    val all                                  = Api.Queries.map(q => q.operationName -> "h").toMap
    val without                              = all - BrowserQueries.WebFile.operationName
    def catalog(hashes: Map[String, String]) =
      json(s"""{"queries":{${hashes.map((k, v) => s"\"$k\":\"$v\"").mkString(",")}}}""")
    expect(Api.fromCatalog(catalog(all)).isRight) and
      expect(Api.fromCatalog(catalog(without)).left.exists(_.contains("WebFile")))
  }

  test("an answer with errors is their messages; a stale page is told to reload") {
    expect.same(
      Left("boom; bang"),
      Api.answer(json("""{"errors":[{"message":"boom"},{"message":"bang"}]}"""))
    ) and
      expect(
        Api
          .answer(json("""{"errors":[{"message":"PersistedQueryNotFound"}]}"""))
          .left
          .exists(_.contains("reload"))
      )
  }
}
