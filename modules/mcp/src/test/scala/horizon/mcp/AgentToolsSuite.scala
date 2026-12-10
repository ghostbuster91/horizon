package horizon.mcp

import cats.effect.IO
import cats.syntax.all.*
import io.circe.JsonObject
import weaver.SimpleIOSuite

import horizon.client.RepoSlug
import horizon.mcp.tools.{
  DefinitionPrecision,
  DependentInfo,
  FilePosition,
  FileRequest,
  Location,
  PackageInfo,
  RelatedSymbol,
  ResolvedVersion,
  SnapshotInfo,
  SnapshotKind,
  SymbolScope
}

object AgentToolsSuite extends SimpleIOSuite {

  private val Zinc =
    "semanticdb maven maven/org.scala-sbt/zinc_2.13 2.1.0 sbt/internal/inc/Incremental#"

  private val Base: String  = "semanticdb maven maven/org.scala-sbt/zinc_2.13 2.1.0 sbt/Base#"
  private val Other: String = "semanticdb maven maven/org.scala-sbt/zinc_2.13 2.1.0 sbt/Other#"

  private val Sentinel: String = "scip-java maven . . com/acme/Util#format()."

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
         |  "definition":${location("Incremental.scala", 9)},"resolution":"EXACT",
         |  "definitions":[${location("Incremental.scala", 9)}],
         |  "relationships":[
         |    {"isImplementation":true,"symbol":{"text":"$Base","displayName":"Base","definition":null}},
         |    {"isImplementation":false,"symbol":{"text":"$Other","displayName":"Other","definition":null}}]}}""".stripMargin
    }
    AgentTools.instance(api, None).describeSymbol(Some(Zinc)).map { out =>
      expect.same(Some("class"), out.kind) and
        expect.same(List("Drives it."), out.documentation) and
        expect.same(Some(PackageInfo("org.scala-sbt:zinc_2.13", "2.1.0")), out._package) and
        expect.same(
          List(Location("sbt/zinc", "Incremental.scala", "abc", 10, 5, 10, 15)),
          out.definitions
        ) and
        expect.same(Some(DefinitionPrecision.EXACT), out.definitionPrecision) and
        expect.same(List(RelatedSymbol(Base, Some("Base"), None)), out.supertypes)
    }
  }

  test("describe_symbol of a symbol nobody can see says how to find one") {
    val api = StubGraphQL { case ("McpSymbol", _) => """{"symbol":null}""" }
    AgentTools.instance(api, None).describeSymbol(Some("nope")).attempt.map {
      case Left(ToolInputError(message)) => expect(message.contains("search_symbols"))
      case other                         => failure(s"expected a ToolInputError, got $other")
    }
  }

  test("a repository whose default branch is not indexed points at list_snapshots and revision") {
    val api = StubGraphQL { case ("McpFiles", _) => """{"repository":{"snapshot":null}}""" }
    AgentTools.instance(api, None).findFiles("acme/xyz", "Main", 10, None).attempt.map {
      case Left(ToolInputError(message)) =>
        expect(message.contains("default branch")) and
          expect(message.contains("list_snapshots")) and
          expect(message.contains("revision"))
      case other => failure(s"expected a ToolInputError, got $other")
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
      all <- AgentTools
               .instance(api, None)
               .findReferences(100, Some(Zinc), excludeRepository = Some("sbt/io"))
      two <- AgentTools.instance(api, None).findReferences(2, Some(Zinc))
    } yield expect.same(3, all.locations.size) and
      expect(!all.truncated) and
      expect.same(List("A.scala", "B.scala"), all.files.map(_.path)) and
      expect.same(2, two.locations.size) and
      expect(two.truncated) and
      expect.same(List("A.scala"), two.files.map(_.path)) and
      expect.same(3, two.totalCount)
  }

  test("find_references at a position asks for the 0-based position in that file") {
    val api = StubGraphQL {
      case ("McpReferencesAt", vars)
          if int(vars, "line").contains(4) && int(vars, "character").contains(9) &&
            str(vars, "owner").contains("acme") && str(vars, "path").contains("Main.java") =>
        s"""{"repository":{"snapshot":{"commitSha":"abc","document":{"symbol":{"references":{
           |  "totalCount":1,"groups":[{"repoOwner":"sbt","repoName":"zinc","path":"A.scala","count":1}],
           |  "nodes":[${location(
            "A.scala",
            1
          )}],"pageInfo":{"hasNextPage":false,"endCursor":null}}}}}}}""".stripMargin
    }
    val position = FilePosition("acme/billing", "Main.java", 5, 10)
    AgentTools.instance(api, None).findReferences(100, at = Some(position)).map { out =>
      expect.same(List(Location("sbt/zinc", "A.scala", "abc", 2, 5, 2, 15)), out.locations)
    }
  }

  test("a position with nothing on it says where to look") {
    val api = StubGraphQL { case ("McpSymbolAt", _) =>
      """{"repository":{"snapshot":{"commitSha":"abc","document":{"symbol":null}}}}"""
    }
    AgentTools
      .instance(api, None)
      .describeSymbol(at = Some(FilePosition("acme/billing", "Main.java", 1, 1)))
      .attempt
      .map {
        case Left(ToolInputError(message)) => expect(message.contains("symbols_at"))
        case other                         => failure(s"expected a ToolInputError, got $other")
      }
  }

  test("a symbol must be named exactly one way") {
    val tools    = AgentTools.instance(StubGraphQL.none, None)
    val position = FilePosition("acme/billing", "Main.java", 1, 1)
    (
      tools.describeSymbol().attempt,
      tools.findImplementations(10, Some(Zinc), at = Some(position)).attempt
    ).mapN {
      case (Left(ToolInputError(neither)), Left(ToolInputError(both))) =>
        expect(neither.contains("at")) and expect(both.contains("not both"))
      case other => failure(s"expected two ToolInputErrors, got $other")
    }
  }

  test("an unpublished repository's symbol string alone points at in, and at the position form") {
    val api = StubGraphQL { case ("McpSymbol", _) => """{"symbol":null}""" }
    AgentTools.instance(api, None).describeSymbol(Some(Sentinel)).attempt.map {
      case Left(ToolInputError(message)) =>
        expect(message.contains("publishes no package")) and
          expect(message.contains("pass in with it")) and
          expect(message.contains("or at:"))
      case other => failure(s"expected a ToolInputError, got $other")
    }
  }

  test("a symbol is asked about in the repository and revision `in` names") {
    def asked(vars: JsonObject): Option[(String, String, Option[String])] =
      vars("in").flatMap(_.asObject).flatMap { in =>
        (str(in, "owner"), str(in, "name"))
          .mapN((owner, name) => (owner, name, str(in, "revision")))
      }
    val described =
      s"""{"symbol":{"text":"$Sentinel","displayName":"format","kind":null,"signature":null,
         |  "documentation":[],"package":null,"definition":${location("Util.java", 3)},
         |  "resolution":"EXACT","definitions":[${location("Util.java", 3)}],
         |  "relationships":[]}}""".stripMargin
    val api = StubGraphQL {
      case ("McpSymbol", vars)
          if str(vars, "text").contains(Sentinel) &&
            asked(vars).contains(("acme", "billing", Some("v1"))) =>
        described
      case ("McpReferences", vars) if asked(vars).contains(("acme", "billing", None)) =>
        """{"symbol":{"references":{"totalCount":0,"groups":[],"nodes":[],
          |  "pageInfo":{"hasNextPage":false,"endCursor":null}}}}""".stripMargin
      // With no `in`, the variable is sent as null: the query is one query either way.
      case ("McpImplementations", vars) if vars("in").exists(_.isNull) =>
        """{"symbol":{"implementations":{"nodes":[],
          |  "pageInfo":{"hasNextPage":false,"endCursor":null}}}}""".stripMargin
    }
    val tools = AgentTools.instance(api, None)
    for {
      symbol <- tools.describeSymbol(Some(Sentinel), Some(SymbolScope("acme/billing", Some("v1"))))
      refs   <- tools.findReferences(10, Some(Sentinel), Some(SymbolScope("acme/billing")))
      impls  <- tools.findImplementations(10, Some(Zinc))
    } yield expect.same(Sentinel, symbol.symbol) and
      expect.same(0, refs.totalCount) and
      expect.same(Nil, impls.locations)
  }

  test("in the checkout's repository, `in` with no revision is the checkout's indexed commit") {
    val api = StubGraphQL {
      case ("McpNearestSnapshot", _) => """{"repository":{"nearestSnapshot":{"commitSha":"h1"}}}"""
      case ("McpReferences", vars)
          if vars("in").flatMap(_.asObject).flatMap(str(_, "revision")).contains("h1") =>
        """{"symbol":{"references":{"totalCount":4,"groups":[],"nodes":[],
          |  "pageInfo":{"hasNextPage":false,"endCursor":null}}}}""".stripMargin
    }
    AgentTools
      .instance(api, Some(checkout))
      .findReferences(10, Some(Sentinel), Some(SymbolScope("acme/billing")))
      .map(out => expect.same(4, out.totalCount))
  }

  test("a symbol that is not in the repository `in` names says so, and `in` goes with symbol") {
    val api   = StubGraphQL { case ("McpSymbol", _) => """{"symbol":null}""" }
    val tools = AgentTools.instance(api, None)
    val in    = Some(SymbolScope("acme/billing", Some("v1")))
    (
      tools.describeSymbol(Some(Sentinel), in).attempt,
      tools.describeSymbol(Some(Sentinel), Some(SymbolScope("billing"))).attempt,
      tools.describeSymbol(None, in, Some(FilePosition("acme/billing", "Main.java", 1, 1))).attempt
    ).mapN {
      case (
            Left(ToolInputError(missing)),
            Left(ToolInputError(malformed)),
            Left(ToolInputError(both))
          ) =>
        expect(missing.contains("in acme/billing at v1")) and
          expect(missing.contains("list_snapshots")) and
          expect(malformed.contains("owner/name")) and
          expect(both.contains("in goes with symbol"))
      case other => failure(s"expected three ToolInputErrors, got $other")
    }
  }

  test("find_references refuses a malformed repository to exclude") {
    AgentTools
      .instance(StubGraphQL.none, None)
      .findReferences(10, Some(Zinc), excludeRepository = Some("zinc"))
      .attempt
      .map {
        case Left(ToolInputError(message)) => expect(message.contains("owner/name"))
        case other                         => failure(s"expected a ToolInputError, got $other")
      }
  }

  test("symbols_at asks for 0-based lines and leaves out local symbols") {
    val api = StubGraphQL {
      case ("McpDocumentOccurrences", vars)
          if int(vars, "startLine").contains(4) && int(vars, "endLine").contains(6) =>
        s"""{"repository":{"snapshot":{"commitSha":"abc","document":{"definitionsOnly":false,"occurrences":[
           |  {"range":{"startLine":4,"startCharacter":0,"endLine":4,"endCharacter":3},"isDefinition":true,
           |   "symbol":{"text":"local 0","displayName":null,"definition":null}},
           |  {"range":{"startLine":5,"startCharacter":2,"endLine":5,"endCharacter":13},"isDefinition":false,
           |   "symbol":{"text":"$Zinc","displayName":"Incremental","resolution":"APPROXIMATE","definition":${location(
            "Incremental.scala",
            9
          )}}}
           |]}}}}""".stripMargin
    }
    AgentTools.instance(api, None).symbolsAt("sbt/sbt", "Main.scala", 5, None, Some(7)).map { out =>
      expect.same("abc", out.commit) and
        expect.same(List(Zinc), out.occurrences.map(_.symbol)) and
        expect(!out.definitionsOnly) and
        expect.same(
          List(Some(DefinitionPrecision.APPROXIMATE)),
          out.occurrences.map(_.definitionPrecision)
        ) and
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
    AgentTools.instance(api, None).readFile("sbt/zinc", "X.scala", 2, None, Some(3)).map { out =>
      expect.same("     2\tb\n     3\tc", out.content) and
        expect.same((2, 3, 4), (out.startLine, out.endLine, out.totalLines)) and
        expect.same(Some("scala"), out.language)
    }
  }

  test("read_file past the end returns no lines rather than failing") {
    val api = StubGraphQL { case ("McpFileText", _) =>
      """{"repository":{"snapshot":{"commitSha":"abc","document":{"language":null,"text":"a"}}}}"""
    }
    AgentTools.instance(api, None).readFile("sbt/zinc", "X.scala", 5, None, None).map { out =>
      expect.same("", out.content) and expect.same((5, 4), (out.startLine, out.endLine))
    }
  }

  test("an unknown repository and a missing revision each say what to do") {
    val api = StubGraphQL {
      case ("McpTree", vars) if str(vars, "name").contains("gone") => """{"repository":null}"""
      case ("McpTree", _)                                          => """{"repository":{"snapshot":null}}"""
    }
    val tools = AgentTools.instance(api, None)
    (
      tools.listFiles("sbt/gone", None, None).attempt,
      tools.listFiles("sbt/zinc", None, Some("v9")).attempt
    )
      .flatMapN { (gone, v9) =>
        IO.pure(
          expect(gone.left.exists(_.getMessage.contains("list_repositories"))) and
            expect(v9.left.exists(_.getMessage.contains("list_snapshots")))
        )
      }
  }

  /** A checkout of `acme/billing` at `h2`, whose `Main.java` gained two lines at the top
    * since `h1`, the newest indexed ancestor.
    */
  private val indexedMain: String =
    List("class Main {", "  void run() {", "    format();", "  }", "}")
      .mkString("\n") + "\n"

  private val checkout: Checkout[IO] = new Checkout[IO] {
    val repository: RepoSlug                   = RepoSlug("acme", "billing")
    def ancestry: IO[List[String]]             = IO.pure(List("h2", "h1"))
    def read(path: String): IO[Option[String]] =
      IO.pure(Option.when(path == "Main.java")("// new\n// new\n" + indexedMain))
  }

  private val Format: String = "scip-java maven . . com/acme/Util#format()."

  private val billing = StubGraphQL {
    case ("McpNearestSnapshot", vars) if vars("commits").exists(_.asArray.exists(_.size == 2)) =>
      """{"repository":{"nearestSnapshot":{"commitSha":"h1"}}}"""
    case ("McpFileText", vars) if str(vars, "revision").contains("h1") =>
      s"""{"repository":{"snapshot":{"commitSha":"h1","document":{"language":"java",
         |  "text":${io.circe.Json.fromString(indexedMain).noSpaces}}}}}""".stripMargin
    case ("McpDocumentOccurrences", vars)
        if str(vars, "revision").contains("h1") && int(vars, "startLine").contains(1) &&
          int(vars, "endLine").contains(2) =>
      s"""{"repository":{"snapshot":{"commitSha":"h1","document":{"definitionsOnly":false,"occurrences":[
         |  {"range":{"startLine":2,"startCharacter":4,"endLine":2,"endCharacter":10},"isDefinition":false,
         |   "symbol":{"text":"$Format","displayName":"format","resolution":"EXACT","definition":null}}
         |]}}}}""".stripMargin
    case ("McpReferencesAt", vars)
        if str(vars, "revision").contains("h1") && int(vars, "line").contains(2) =>
      """{"repository":{"snapshot":{"commitSha":"h1","document":{"symbol":{"references":{
        |  "totalCount":0,"groups":[],"nodes":[],"pageInfo":{"hasNextPage":false,"endCursor":null}}}}}}}""".stripMargin
  }

  test(
    "in the checkout's repository, symbols_at answers from the nearest indexed ancestor, in the checkout's lines"
  ) {
    AgentTools
      .instance(billing, Some(checkout))
      .symbolsAt("acme/billing", "Main.java", 4, None, Some(5))
      .map { out =>
        expect.same("h1", out.commit) and
          expect(out.checkout) and
          expect.same(List((Format, 5, 5)), out.occurrences.map(o => (o.symbol, o.line, o.column)))
      }
  }

  test("in the checkout's repository, at is the checkout's line") {
    AgentTools
      .instance(billing, Some(checkout))
      .findReferences(10, at = Some(FilePosition("acme/billing", "Main.java", 5, 5)))
      .map(out => expect.same(0, out.totalCount))
  }

  test("a line changed in the checkout since the indexed commit has no answer, and says why") {
    AgentTools
      .instance(billing, Some(checkout))
      .symbolsAt("acme/billing", "Main.java", 1, None, Some(2))
      .attempt
      .map {
        case Left(ToolInputError(message)) =>
          expect(message.contains("changed in your checkout since h1")) and
            expect(message.contains("revision h1"))
        case other => failure(s"expected a ToolInputError, got $other")
      }
  }

  test("other repositories, or a named revision, are answered as asked, untranslated") {
    val api = StubGraphQL {
      case ("McpDocumentOccurrences", vars) if str(vars, "revision").contains("v1") =>
        """{"repository":{"snapshot":{"commitSha":"c1","document":{"definitionsOnly":true,"occurrences":[]}}}}"""
    }
    val tools = AgentTools.instance(api, Some(checkout))
    (
      tools.symbolsAt("acme/billing", "Main.java", 1, Some("v1"), None),
      tools.symbolsAt("acme/other", "Main.java", 1, Some("v1"), None)
    ).mapN((named, other) =>
      expect(!named.checkout && named.definitionsOnly) and expect(!other.checkout)
    )
  }

  test("find_dependents passes the range through and reads what is known and unknown") {
    val api = StubGraphQL {
      case ("McpPackageDependents", vars)
          if str(vars, "name").contains("org.apache.logging.log4j:log4j-core") &&
            str(vars, "atLeast").contains("2.0") && str(vars, "below").contains("2.17.1") &&
            vars("version").exists(_.isNull) && int(vars, "first").contains(200) &&
            vars("excludeScopes")
              .flatMap(_.asArray)
              .exists(_.flatMap(_.asString) == Vector("TEST")) =>
        """{"packageDependents":{"nodes":[
          |  {"repoOwner":"acme","repoName":"billing","commitSha":"h1","resolved":[
          |    {"version":"2.14.1","scope":"COMPILE"},{"version":"2.16.0","scope":null}]}],
          |  "repositoryCount":1,"repositoriesWithoutDependencyList":4}}""".stripMargin
    }
    AgentTools
      .instance(api, None)
      .findDependents(
        "org.apache.logging.log4j:log4j-core",
        true,
        500,
        None,
        Some("2.0"),
        Some("2.17.1")
      )
      .map { found =>
        expect.same(1, found.repositoryCount) and
          expect.same(4, found.unknownCount) and
          expect.same(
            List(
              DependentInfo(
                "acme/billing",
                "h1",
                List(ResolvedVersion("2.14.1", Some("compile")), ResolvedVersion("2.16.0", None))
              )
            ),
            found.dependents
          )
      }
  }

  test("find_dependents refuses a version and a range together") {
    AgentTools
      .instance(StubGraphQL(PartialFunction.empty), None)
      .findDependents("g:a", false, 10, Some("1.0"), None, Some("2.0"))
      .attempt
      .map(result => expect(result.left.exists(_.isInstanceOf[ToolInputError])))
  }

  test("find_files and list_snapshots read the API's answers, and name the checkout's commit") {
    val api = StubGraphQL {
      case ("McpFiles", vars)
          if str(vars, "query").contains("Util") && str(vars, "revision").contains("h1") =>
        """{"repository":{"snapshot":{"commitSha":"h1","files":["Util.java","src/Util.java"]}}}"""
      case ("McpNearestSnapshot", _) => """{"repository":{"nearestSnapshot":{"commitSha":"h1"}}}"""
      case ("McpSnapshots", _)       =>
        """{"repository":{"owner":"acme","name":"billing","defaultBranch":"main","snapshots":{"nodes":[
          |  {"commitSha":"h1","ref":"refs/heads/main","kind":"BRANCH_HEAD","indexedAt":"2026-11-28T10:00:00Z"},
          |  {"commitSha":"t1","ref":"refs/tags/v1","kind":"RELEASE","indexedAt":null}]}}}""".stripMargin
    }
    val tools = AgentTools.instance(api, Some(checkout))
    (
      tools.findFiles("acme/billing", " Util ", 50, None),
      tools.findFiles("acme/billing", "Util", 1, None),
      tools.listSnapshots("acme/billing", 20)
    )
      .mapN { (files, cut, snapshots) =>
        expect.same(
          ("h1", List("Util.java", "src/Util.java"), false),
          (files.commit, files.paths, files.truncated)
        ) and
          // One more than the limit was asked for, which says more matched.
          expect.same((List("Util.java"), true), (cut.paths, cut.truncated)) and
          expect.same(Some("h1"), snapshots.checkoutCommit) and
          expect.same(
            List(
              SnapshotInfo(
                "h1",
                "refs/heads/main",
                SnapshotKind.BRANCH_HEAD,
                Some("2026-11-28T10:00:00Z")
              ),
              SnapshotInfo("t1", "refs/tags/v1", SnapshotKind.RELEASE, None)
            ),
            snapshots.snapshots
          )
      }
  }

  test(
    "multi-page find_references resolves checkout once, bounds first by limit, and stops on stuck cursors"
  ) {
    for {
      calls <- cats.effect.Ref.of[IO, List[(String, Option[Int])]](Nil)
      api    = new horizon.client.GraphQLClient[IO] {
              def run(query: horizon.queries.PersistedQuery, vars: JsonObject) =
                calls.update(_ :+ (query.operationName, int(vars, "first"))) *> {
                  val raw = (query.operationName, str(vars, "after")) match {
                    case ("McpNearestSnapshot", _) =>
                      """{"repository":{"nearestSnapshot":{"commitSha":"h1"}}}"""
                    case ("McpFileText", _) =>
                      s"""{"repository":{"snapshot":{"commitSha":"h1","document":{"language":"java",
                           |  "text":${io.circe.Json
                          .fromString(indexedMain)
                          .noSpaces}}}}}""".stripMargin
                    case ("McpReferencesAt", None) =>
                      s"""{"repository":{"snapshot":{"commitSha":"h1","document":{"symbol":{"references":{
                           |  "totalCount":3,"groups":[],"nodes":[${location("A.java", 1)}],
                           |  "pageInfo":{"hasNextPage":true,"endCursor":"c1"}}}}}}}""".stripMargin
                    case ("McpReferencesAt", Some("c1")) =>
                      // Stuck server: repeats cursor with empty nodes; client must terminate.
                      """{"repository":{"snapshot":{"commitSha":"h1","document":{"symbol":{"references":{
                          |  "totalCount":3,"groups":[],"nodes":[],
                          |  "pageInfo":{"hasNextPage":true,"endCursor":"c1"}}}}}}}""".stripMargin
                    case other => throw IllegalStateException(s"unexpected: $other")
                  }
                  IO.fromEither(io.circe.parser.parse(raw)).map(_.hcursor)
                }
            }
      out <- AgentTools
               .instance(api, Some(checkout))
               .findReferences(5, at = Some(FilePosition("acme/billing", "Main.java", 5, 5)))
      recorded <- calls.get
    } yield expect.all(
      recorded.count(_._1 == "McpNearestSnapshot") == 1,
      recorded.count(_._1 == "McpFileText") == 1,
      recorded.collect { case ("McpReferencesAt", first) => first } == List(Some(5), Some(4)),
      out.locations.size == 1,
      out.truncated
    )
  }

  private def strs(vars: JsonObject, name: String): List[String] =
    vars(name).flatMap(_.asArray).toList.flatten.flatMap(_.asString)

  private def texts(commit: String, documents: (String, String)*): String = {
    val docs = documents.map { (path, text) =>
      s"""{"path":"$path","language":"java","text":${io.circe.Json.fromString(text).noSpaces}}"""
    }
    s"""{"repository":{"snapshot":{"commitSha":"$commit","documents":[${docs.mkString(",")}]}}}"""
  }

  test(
    "read_files asks once per repository and revision, and answers each file in the order asked"
  ) {
    for {
      calls <- cats.effect.Ref.of[IO, List[(String, Option[String], List[String])]](Nil)
      api    = new horizon.client.GraphQLClient[IO] {
              def run(query: horizon.queries.PersistedQuery, vars: JsonObject) =
                calls.update(
                  _ :+ (str(vars, "name").orEmpty, str(vars, "revision"), strs(vars, "paths"))
                ) *> {
                  val raw = (query.operationName, str(vars, "name")) match {
                    case ("McpFileTexts", Some("zinc")) =>
                      texts("abc", "A.java" -> "a1\na2\na3\n", "B.java" -> "b1\n")
                    case ("McpFileTexts", Some("gone")) => """{"repository":null}"""
                    case other                          => throw IllegalStateException(s"unexpected: $other")
                  }
                  IO.fromEither(io.circe.parser.parse(raw)).map(_.hcursor)
                }
            }
      out <- AgentTools
               .instance(api, None)
               .readFiles(
                 List(
                   FileRequest(repository = "sbt/zinc", path = "B.java"),
                   FileRequest(repository = "sbt/gone", path = "X.java"),
                   FileRequest(
                     repository = "sbt/Zinc",
                     path = "/A.java",
                     startLine = 2,
                     endLine = Some(3)
                   ),
                   FileRequest(repository = "sbt/zinc", path = "Missing.java"),
                   FileRequest(repository = "zinc", path = "A.java"),
                   FileRequest(
                     repository = "sbt/zinc",
                     path = "A.java",
                     startLine = 3,
                     endLine = Some(1)
                   )
                 )
               )
      recorded <- calls.get
    } yield {
      val files = out.files
      expect.same(6, files.size) and
        expect.same(
          List(("zinc", None, List("B.java", "A.java", "Missing.java"))),
          recorded.filter(_._1 == "zinc")
        ) and
        expect.same(1, recorded.count(_._1 == "gone")) and
        expect.same(Some("     1\tb1"), files(0).content) and
        expect(files(1).error.exists(_.contains("list_repositories")), files(1).toString) and
        expect.same(Some("     2\ta2\n     3\ta3"), files(2).content) and
        expect.same(
          (Some(2), Some(3), Some(3)),
          (files(2).startLine, files(2).endLine, files(2).totalLines)
        ) and
        expect.same(Some("abc"), files(2).commit) and
        expect(files(3).error.exists(_.contains("list_files")), files(3).toString) and
        expect(files(4).error.exists(_.contains("owner/name")), files(4).toString) and
        expect(files(5).error.exists(_.contains("before startLine")), files(5).toString) and
        expect(files.filter(_.error.isDefined).forall(_.content.isEmpty))
    }
  }

  test("read_files stops at its line budget, and says how to read the rest") {
    val big = (1 to 5000).map(n => s"line $n").mkString("\n")
    val api = StubGraphQL { case ("McpFileTexts", _) =>
      texts("abc", "A.java" -> big, "B.java" -> big, "C.java" -> "c\n")
    }
    AgentTools
      .instance(api, None)
      .readFiles(
        List(
          FileRequest(repository = "sbt/zinc", path = "A.java", endLine = Some(4000)),
          FileRequest(repository = "sbt/zinc", path = "B.java", endLine = Some(4000)),
          FileRequest(
            repository = "sbt/zinc",
            path = "A.java",
            startLine = 4001,
            endLine = Some(5000)
          ),
          // 2000 lines by default, past the 10000: refused, while C's one line still fits.
          FileRequest(repository = "sbt/zinc", path = "B.java"),
          FileRequest(repository = "sbt/zinc", path = "C.java")
        )
      )
      .map { out =>
        expect.same(
          List(false, false, false, true, false),
          out.files.map(_.error.isDefined)
        ) and
          expect(out.files(3).error.exists(_.contains("another call")), out.files(3).toString)
      }
  }

  test("read_files takes between 1 and 50 files") {
    val tools = AgentTools.instance(StubGraphQL.none, None)
    val many  = List.fill(AgentTools.MaxReadFiles + 1)(FileRequest(repository = "a/b", path = "X"))
    (tools.readFiles(Nil).attempt, tools.readFiles(many).attempt).mapN { (none, tooMany) =>
      expect(none.left.exists(_.isInstanceOf[ToolInputError])) and
        expect(tooMany.left.exists(_.getMessage.contains("another call")))
    }
  }

  test("read_file rejects endLine before startLine and handles Int.MaxValue startLine") {
    val api = StubGraphQL { case ("McpFileText", _) =>
      """{"repository":{"snapshot":{"commitSha":"abc","document":{"language":null,"text":"a\nb\n"}}}}"""
    }
    val tools = AgentTools.instance(api, None)
    (
      tools.readFile("sbt/zinc", "X.scala", 5, None, Some(2)).attempt,
      tools.readFile("sbt/zinc", "X.scala", Int.MaxValue, None, None)
    ).mapN { (inverted, maxStart) =>
      expect(inverted.left.exists(_.isInstanceOf[ToolInputError])) and
        expect.same("", maxStart.content)
    }
  }

  test("search_text converts 0-based line/column to 1-based and forwards filters") {
    val api = StubGraphQL {
      case ("McpSearchText", vars)
          if str(vars, "query").contains("kafka.topic") &&
            vars("regex").flatMap(_.asBoolean).contains(true) &&
            vars("caseSensitive").flatMap(_.asBoolean).contains(true) &&
            str(vars, "path").contains("*.conf") &&
            int(vars, "first").contains(200) &&
            vars("repository").flatMap(_.hcursor.get[String]("owner").toOption).contains("acme") &&
            vars("exclude").flatMap(_.hcursor.get[String]("name").toOption).contains("local") =>
        """{"searchText":{
          |  "truncated":true,
          |  "fileCount":1,
          |  "matches":[{
          |    "repoOwner":"acme",
          |    "repoName":"orders",
          |    "path":"application.conf",
          |    "commitSha":"deadbeef",
          |    "line":0,
          |    "column":4,
          |    "snippet":"    kafka.topic = \"orders\""
          |  }]
          |}}""".stripMargin
    }
    val tools = AgentTools.instance(api, None)
    for {
      out <- tools.searchText(
               query = "kafka.topic",
               regex = true,
               caseSensitive = true,
               limit = 500, // clamped to 200
               repository = Some("acme/orders"),
               excludeRepository = Some("acme/local"),
               path = Some("*.conf")
             )
      short   <- tools.searchText("ab", false, false, 50, None, None, None).attempt
      badRepo <- tools.searchText("kafka", false, false, 50, Some("not-a-slug"), None, None).attempt
    } yield expect.all(
      out.truncated,
      out.fileCount == 1,
      out.matches == List(
        horizon.mcp.tools.TextMatch(
          repository = "acme/orders",
          path = "application.conf",
          commit = "deadbeef",
          line = 1,
          column = 5,
          snippet = "    kafka.topic = \"orders\""
        )
      ),
      short.left.exists(_.isInstanceOf[ToolInputError]),
      badRepo.left.exists(_.isInstanceOf[ToolInputError])
    )
  }
}
