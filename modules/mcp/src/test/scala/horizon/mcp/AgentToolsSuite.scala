package horizon.mcp

import cats.effect.IO
import cats.syntax.all.*
import io.circe.JsonObject
import weaver.SimpleIOSuite

import horizon.mcp.tools.{Location, PackageInfo}

object AgentToolsSuite extends SimpleIOSuite {

  private val Zinc =
    "semanticdb maven maven/org.scala-sbt/zinc_2.13 2.1.0 sbt/internal/inc/Incremental#"

  private def location(path: String, line: Int): String =
    s"""{"repoOwner":"sbt","repoName":"zinc","path":"$path","commitSha":"abc",
       | "range":{"startLine":$line,"startCharacter":4,"endLine":$line,"endCharacter":15}}""".stripMargin

  private def int(vars: JsonObject, name: String): Option[Int] =
    vars(name).flatMap(_.asNumber).flatMap(_.toInt)
  private def str(vars: JsonObject, name: String): Option[String] = vars(name).flatMap(_.asString)

  test("describe_symbol numbers from 1, inclusive, and names the SCIP kind") {
    val api = StubGraphQL {
      case ("McpSymbol", vars) if str(vars, "text").contains(Zinc) =>
        s"""{"symbol":{"text":"$Zinc","displayName":"Incremental","kind":7,"signature":"object Incremental",
         |  "documentation":["Drives it.", " "],"package":{"name":"org.scala-sbt:zinc_2.13","version":"2.1.0"},
         |  "definitions":[${location("Incremental.scala", 9)}]}}""".stripMargin
    }
    AgentTools.instance(api).describeSymbol(Zinc).map { out =>
      expect.same(Some("class"), out.kind) and
        expect.same(List("Drives it."), out.documentation) and
        expect.same(Some(PackageInfo("org.scala-sbt:zinc_2.13", "2.1.0")), out._package) and
        expect.same(
          List(Location("sbt/zinc", "Incremental.scala", "abc", 10, 5, 10, 15)),
          out.definitions
        )
    }
  }

  test("describe_symbol of a symbol nobody can see says how to find one") {
    val api = StubGraphQL { case ("McpSymbol", _) => """{"symbol":null}""" }
    AgentTools.instance(api).describeSymbol("nope").attempt.map {
      case Left(ToolInputError(message)) => expect(message.contains("search_symbols"))
      case other                         => failure(s"expected a ToolInputError, got $other")
    }
  }

  test(
    "find_references follows pages up to the limit and keeps the counts of the files it returns"
  ) {
    def page(after: Option[String]): String = after match {
      case None =>
        s"""{"symbol":{"references":{"totalCount":3,
           |  "groups":[{"repoOwner":"sbt","repoName":"zinc","path":"A.scala","count":2}],
           |  "nodes":[${location("A.scala", 1)},${location("A.scala", 2)}],
           |  "pageInfo":{"hasNextPage":true,"endCursor":"c1"}}}}""".stripMargin
      case Some(_) =>
        s"""{"symbol":{"references":{"totalCount":3,
           |  "groups":[{"repoOwner":"sbt","repoName":"zinc","path":"B.scala","count":1}],
           |  "nodes":[${location("B.scala", 3)}],
           |  "pageInfo":{"hasNextPage":false,"endCursor":null}}}}""".stripMargin
    }
    val api = StubGraphQL { case ("McpReferences", vars) => page(str(vars, "after")) }
    for {
      all <- AgentTools.instance(api).findReferences(Zinc, 100, Some("sbt/io"))
      two <- AgentTools.instance(api).findReferences(Zinc, 2, None)
    } yield expect.same(3, all.locations.size) and
      expect(!all.truncated) and
      expect.same(List("A.scala", "B.scala"), all.files.map(_.path)) and
      expect.same(2, two.locations.size) and
      expect(two.truncated) and
      expect.same(List("A.scala"), two.files.map(_.path)) and
      expect.same(3, two.totalCount)
  }

  test("find_references refuses a malformed repository to exclude") {
    AgentTools.instance(StubGraphQL.none).findReferences(Zinc, 10, Some("zinc")).attempt.map {
      case Left(ToolInputError(message)) => expect(message.contains("owner/name"))
      case other                         => failure(s"expected a ToolInputError, got $other")
    }
  }

  test("symbols_at asks for 0-based lines and leaves out local symbols") {
    val api = StubGraphQL {
      case ("McpOccurrences", vars)
          if int(vars, "startLine").contains(4) && int(vars, "endLine").contains(6) =>
        s"""{"repository":{"snapshot":{"commitSha":"abc","document":{"occurrences":[
           |  {"range":{"startLine":4,"startCharacter":0,"endLine":4,"endCharacter":3},"isDefinition":true,
           |   "symbol":{"text":"local 0","displayName":null,"definition":null}},
           |  {"range":{"startLine":5,"startCharacter":2,"endLine":5,"endCharacter":13},"isDefinition":false,
           |   "symbol":{"text":"$Zinc","displayName":"Incremental","definition":${location(
            "Incremental.scala",
            9
          )}}}
           |]}}}}""".stripMargin
    }
    AgentTools.instance(api).symbolsAt("sbt/sbt", "Main.scala", 5, None, Some(7)).map { out =>
      expect.same("abc", out.commit) and
        expect.same(List(Zinc), out.occurrences.map(_.symbol)) and
        expect.same(
          List((6, 3, 6, 13)),
          out.occurrences.map(o => (o.line, o.column, o.endLine, o.endColumn))
        )
    }
  }

  test("read_file numbers the lines of the window it returns") {
    val api = StubGraphQL { case ("McpFileText", _) =>
      """{"repository":{"snapshot":{"commitSha":"abc","document":{"language":"scala","text":"a\nb\nc\nd\n"}}}}"""
    }
    AgentTools.instance(api).readFile("sbt/zinc", "X.scala", 2, None, Some(3)).map { out =>
      expect.same("     2\tb\n     3\tc", out.content) and
        expect.same((2, 3, 4), (out.startLine, out.endLine, out.totalLines)) and
        expect.same(Some("scala"), out.language)
    }
  }

  test("read_file past the end returns no lines rather than failing") {
    val api = StubGraphQL { case ("McpFileText", _) =>
      """{"repository":{"snapshot":{"commitSha":"abc","document":{"language":null,"text":"a"}}}}"""
    }
    AgentTools.instance(api).readFile("sbt/zinc", "X.scala", 5, None, None).map { out =>
      expect.same("", out.content) and expect.same((5, 4), (out.startLine, out.endLine))
    }
  }

  test("an unknown repository and a missing revision each say what to do") {
    val api = StubGraphQL {
      case ("McpTree", vars) if str(vars, "name").contains("gone") => """{"repository":null}"""
      case ("McpTree", _)                                          => """{"repository":{"snapshot":null}}"""
    }
    val tools = AgentTools.instance(api)
    (
      tools.listFiles("sbt/gone", None, None).attempt,
      tools.listFiles("sbt/zinc", None, Some("v9")).attempt
    )
      .flatMapN { (gone, v9) =>
        IO.pure(
          expect(gone.left.exists(_.getMessage.contains("list_repositories"))) and
            expect(v9.left.exists(_.getMessage.contains("omit revision")))
        )
      }
  }
}
