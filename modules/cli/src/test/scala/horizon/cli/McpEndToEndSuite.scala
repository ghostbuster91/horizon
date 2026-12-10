package horizon.cli

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import com.comcast.ip4s.*
import fs2.io.net.Network
import mcptraits.McpServerApi
import modelcontextprotocol.ContentBlock
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.{Router, Server}
import org.http4s.{HttpRoutes, Uri}
import smithy4s.{Document, Schema}
import weaver.IOSuite
import zio.Task
import zio.interop.catz.*

import horizon.api.CrossRepoFixture.*
import horizon.api.CrossRepoIngest.runZio
import horizon.api.http.GraphQLRoutes
import horizon.api.{CrossRepoIngest, Env}
import horizon.auth.{AppUsers, UserSessions}
import horizon.client.{GraphQLClient, RepoSlug}
import horizon.mcp.tools.*
import horizon.mcp.{AgentTools, Checkout, McpServer, ServerInfo}

/** `horizon mcp`'s tools against a real Horizon: the cross-repository fixture ingested by
  * the real worker, the api's GraphQL routes served by ember over real HTTP with exactly
  * the persisted queries the api registers, and the agent asking as a human with an `hzs_`
  * session, the way `horizon login` leaves it. Only stdio is left out — `McpStdioSuite`
  * covers the transport; what this adds is that every tool's query runs by hash, through
  * the ACL, and the tools read the real answers correctly.
  */
object McpEndToEndSuite extends IOSuite {

  /** The tools as a human sees them, and as an anonymous caller does. */
  final case class Agents(
      human: McpServerApi[IO],
      anonymous: McpServerApi[IO],
      /** A human working in a checkout of `billing`, one commit past the indexed one, whose
        * `Main.java` gained a line at the top since.
        */
      inBilling: McpServerApi[IO]
  )

  override type Res = Agents

  override def sharedResource: Resource[IO, Agents] =
    for {
      ingested  <- CrossRepoIngest.resource("cli_mcp_e2e")
      resources <- ingested.harness.resources
      token     <-
        Resource.eval(resources.pool.use { session =>
          AppUsers
            .sql(session)
            .upsert(4242L, "agent")
            .flatMap(
              UserSessions.sql(session, resources.sessionCipher).create(_, "ghe-token", Nil, 1.hour)
            )
        })
      mounted <- Resource.eval(
                   runZio(
                     GraphQLRoutes.build(
                       resources,
                       Env.live(resources),
                       GraphQLRoutes.DefaultApiPath,
                       persistedQueries = horizon.api.Main.PersistedQueries
                     )
                   )
                 )
      server <- serve(Router(s"/${GraphQLRoutes.DefaultApiPath}" -> mounted.graphql))
      client <- EmberClientBuilder.default[IO].build
      base    = Uri.unsafeFromString(s"http://127.0.0.1:${server.address.getPort}")
    } yield Agents(
      agent(GraphQLClient.instance(client, base, Some(token.bearerValue))),
      agent(GraphQLClient.instance(client, base, None)),
      agent(GraphQLClient.instance(client, base, Some(token.bearerValue)), Some(billingCheckout))
    )

  private val billingCheckout: Checkout[IO] = new Checkout[IO] {
    val repository: RepoSlug                   = RepoSlug(Org, "billing")
    def ancestry: IO[List[String]]             = IO.pure(List("f" * 40, billing.commitSha))
    def read(path: String): IO[Option[String]] =
      IO.pure(Option.when(path == MainPath)("// a line added since\n" + billingMain.text))
  }

  /** The api's routes on ember, as `horizon.api.Main` serves them, on a free port. */
  private def serve(routes: HttpRoutes[Task]): Resource[IO, Server] = {
    given Network[Task] = Network.forAsync[Task]
    Resource
      .make(
        runZio(
          EmberServerBuilder
            .default[Task]
            .withHost(host"127.0.0.1")
            .withPort(port"0")
            .withHttpApp(routes.orNotFound)
            .build
            .allocated
        )
      )((_, release) => runZio(release))
      .map(_._1)
  }

  private def agent(graphql: GraphQLClient[IO]): McpServerApi[IO] = agent(graphql, None)

  private def agent(graphql: GraphQLClient[IO], checkout: Option[Checkout[IO]]): McpServerApi[IO] =
    McpServer
      .instance(AgentTools.instance(graphql, checkout), ServerInfo("horizon", "test", None))(using
        HorizonTools
      )
      .fold(reason => throw IllegalStateException(reason), identity)

  /** A tool call as the model makes it: arguments as JSON, the result read back from
    * `structuredContent` into the tool's output shape, or the text of an `isError` result.
    */
  private def call[O](tools: McpServerApi[IO], name: String, arguments: String)(using
      schema: Schema[O]
  ): IO[Either[String, O]] =
    IO.fromEither(smithy4s.json.Json.readDocument(arguments))
      .flatMap(args => tools.callTool(name, Some(args)))
      .flatMap { result =>
        val text = result.content.collect { case ContentBlock.TextCase(t) => t.text }.mkString("\n")
        if result.isError.contains(true) then IO.pure(Left(text))
        else
          IO.fromOption(result.structuredContent)(AssertionError(s"$name: no structuredContent"))
            .flatMap(doc => IO.fromEither(Document.Decoder.fromSchema(schema).decode(doc)))
            .map(Right(_))
      }

  private def ok[O](tools: McpServerApi[IO], name: String, arguments: String)(using
      Schema[O]
  ): IO[O] =
    call[O](tools, name, arguments).flatMap(
      _.fold(error => IO.raiseError(AssertionError(s"$name failed: $error")), IO.pure)
    )

  /** A fixture mention as the tools number it: 1-based, end inclusive. */
  private def location(repo: RepoFixture, file: SourceFile, mention: Mention): Location = {
    val span = file.span(mention)
    Location(
      s"$Org/${repo.name}",
      file.path,
      repo.commitSha,
      span.startLine + 1,
      span.startCharacter + 1,
      span.endLine + 1,
      span.endCharacter
    )
  }

  private def json(text: String): String = io.circe.Json.fromString(text).noSpaces

  test("search_symbols finds the library's class, with its definition") { agents =>
    ok[SearchSymbolsOutput](agents.human, "search_symbols", """{"query":"Greeter"}""").map { out =>
      val hit = out.symbols.find(_.symbol == LibGreeter)
      expect(hit.isDefined, out.toString) and
        expect.same(Some(location(mylib, greeterJava, greeterClass)), hit.flatMap(_.definition)) and
        expect.same(Some("Greeter"), hit.flatMap(_.displayName)) and
        // billing calls 1.1.0, which is not indexed: the indexed version answers for it.
        expect(!out.symbols.exists(_.symbol == OldGreeter), out.toString)
    }
  }

  test("search_symbols finds the JDK's class through its caller, and find_references the caller") {
    agents =>
      for {
        found <- ok[SearchSymbolsOutput](agents.human, "search_symbols", """{"query":"String"}""")
        refs  <- ok[FindReferencesOutput](
                  agents.human,
                  "find_references",
                  s"""{"symbol":${json(JdkString)}}"""
                )
      } yield {
        val hit = found.symbols.find(_.symbol == JdkString)
        expect(hit.isDefined, found.toString) and
          expect.same(None, hit.flatMap(_.definition)) and
          expect.same(Some("String"), hit.flatMap(_.displayName)) and
          expect.same(List(location(consumer, appJava, consumerString)), refs.locations)
      }
  }

  test("search_text finds matches across default branches with 1-based positions and ACLs") {
    agents =>
      for {
        humanOut <- ok[SearchTextOutput](
                      agents.human,
                      "search_text",
                      """{"query":"Greeter","excludeRepository":"acme/consumer"}"""
                    )
        anonOut <- ok[SearchTextOutput](
                     agents.anonymous,
                     "search_text",
                     """{"query":"Greeter"}"""
                   )
      } yield expect.all(
        !humanOut.truncated,
        humanOut.matches.nonEmpty,
        humanOut.matches.forall(_.repository != s"$Org/consumer"),
        humanOut.matches.forall(m => m.line >= 1 && m.column >= 1 && m.snippet.contains("Greeter")),
        // Billing is internal, so anonymous only sees public repos (consumer).
        anonOut.matches.forall(_.repository != s"$Org/billing")
      )
  }
  test("describe_symbol gives the release's definition and package") { agents =>
    ok[DescribeSymbolOutput](agents.human, "describe_symbol", s"""{"symbol":${json(LibGreet)}}""")
      .map { out =>
        expect.same(List(location(mylib, greeterJava, greetMethod)), out.definitions) and
          expect.same(Some("1.2.3"), out._package.map(_.version))
      }
  }

  test("find_references aggregates callers across repositories and versions") { agents =>
    for {
      all <- ok[FindReferencesOutput](
               agents.human,
               "find_references",
               s"""{"symbol":${json(LibGreet)}}"""
             )
      rest <- ok[FindReferencesOutput](
                agents.human,
                "find_references",
                s"""{"symbol":${json(LibGreet)},"excludeRepository":"$Org/consumer"}"""
              )
    } yield expect.same(3, all.totalCount) and
      expect.same(
        Set(
          location(consumer, appJava, consumerGreet1),
          location(consumer, appJava, consumerGreet2),
          location(billing, billingMain, billingOldGreet)
        ),
        all.locations.toSet
      ) and
      expect.same(
        Set(
          FileReferenceCount(s"$Org/consumer", appJava.path, 2),
          FileReferenceCount(s"$Org/billing", MainPath, 1)
        ),
        all.files.toSet
      ) and
      expect(!all.truncated) and
      expect.same(List(location(billing, billingMain, billingOldGreet)), rest.locations) and
      expect.same(1, rest.totalCount)
  }

  test("find_references with a limit says it was cut short") { agents =>
    ok[FindReferencesOutput](
      agents.human,
      "find_references",
      s"""{"symbol":${json(LibGreet)},"limit":1}"""
    )
      .map(out =>
        expect.same(1, out.locations.size) and expect(out.truncated) and expect.same(
          3,
          out.totalCount
        )
      )
  }

  test("symbols_at reads the symbol off a line and points at its definition in the library") {
    agents =>
      val line = consumerGreet1.line + 1
      ok[SymbolsAtOutput](
        agents.human,
        "symbols_at",
        s"""{"repository":"$Org/consumer","path":${json(appJava.path)},"line":$line}"""
      )
        .map { out =>
          val greet = out.occurrences.find(_.symbol == LibGreet)
          expect.same(consumer.commitSha, out.commit) and
            expect.same(
              Some(location(mylib, greeterJava, greetMethod)),
              greet.flatMap(_.definition)
            ) and
            expect.same(
              Some((line, location(consumer, appJava, consumerGreet1).column)),
              greet.map(o => (o.line, o.column))
            )
        }
  }

  test("symbols_at keeps two leaves' identical sentinel symbols apart") { agents =>
    val line = billingFormatCall.line + 1
    ok[SymbolsAtOutput](
      agents.human,
      "symbols_at",
      s"""{"repository":"$Org/billing","path":${json(MainPath)},"line":$line}"""
    )
      .map { out =>
        val format = out.occurrences.find(_.symbol == SentinelFormat)
        expect.same(
          Some(location(billing, billingUtil, billingUtilFormat)),
          format.flatMap(_.definition)
        )
      }
  }

  test("describe_symbol says what to do for a sentinel symbol it cannot look up") { agents =>
    call[DescribeSymbolOutput](
      agents.human,
      "describe_symbol",
      s"""{"symbol":${json(SentinelFormat)}}"""
    )
      .map(out => expect(out.left.exists(_.contains("pass in with it")), out.toString))
  }

  /** `in` for a fixture repository, at its default branch. */
  private def in(repo: RepoFixture): String = s"""{"repository":"$Org/${repo.name}"}"""

  test("a sentinel symbol's string, with the repository it is in, is that repository's symbol") {
    agents =>
      // ADR 0053: billing and shipping each have a `Util#format()`, one string, two symbols.
      def described(repo: RepoFixture): IO[DescribeSymbolOutput] =
        ok[DescribeSymbolOutput](
          agents.human,
          "describe_symbol",
          s"""{"symbol":${json(SentinelFormat)},"in":${in(repo)}}"""
        )
      def references(repo: RepoFixture): IO[FindReferencesOutput] =
        ok[FindReferencesOutput](
          agents.human,
          "find_references",
          s"""{"symbol":${json(SentinelFormat)},"in":${in(repo)}}"""
        )
      for {
        inBilling    <- described(billing)
        inShipping   <- described(shipping)
        billingRefs  <- references(billing)
        shippingRefs <- references(shipping)
        elsewhere    <- call[DescribeSymbolOutput](
                       agents.human,
                       "describe_symbol",
                       s"""{"symbol":${json(SentinelFormat)},"in":${in(consumer)}}"""
                     )
        nobody <- call[DescribeSymbolOutput](
                    agents.anonymous,
                    "describe_symbol",
                    s"""{"symbol":${json(SentinelFormat)},"in":${in(billing)}}"""
                  )
      } yield expect.same(
        Some(location(billing, billingUtil, billingUtilFormat)),
        inBilling.definition
      ) and
        expect.same(
          List(location(billing, billingUtil, billingUtilFormat)),
          inBilling.definitions
        ) and
        expect.same(
          Some(location(shipping, shippingUtil, shippingUtilFormat)),
          inShipping.definition
        ) and
        expect.same(
          List(location(billing, billingMain, billingFormatCall)),
          billingRefs.locations
        ) and
        expect.same(2, shippingRefs.totalCount) and
        expect(shippingRefs.locations.forall(_.repository == s"$Org/shipping")) and
        // A repository that has no such symbol, and a caller who cannot read the one that has.
        expect(elsewhere.left.exists(_.contains(s"in $Org/consumer")), elsewhere.toString) and
        expect(nobody.isLeft, nobody.toString)
  }

  test("in a checkout, `in` its repository asks the checkout's newest indexed commit") { agents =>
    ok[DescribeSymbolOutput](
      agents.inBilling,
      "describe_symbol",
      s"""{"symbol":${json(SentinelFormat)},"in":${in(billing)}}"""
    ).map(out =>
      expect.same(Some(location(billing, billingUtil, billingUtilFormat)), out.definition)
    )
  }

  /** `at` for a fixture mention: the position of its first character, 1-based. */
  private def at(repo: RepoFixture, file: SourceFile, mention: Mention): String = {
    val span = file.span(mention)
    s"""{"repository":"$Org/${repo.name}","path":${json(
        file.path
      )},"line":${span.startLine + 1},"column":${span.startCharacter + 1}}"""
  }

  test("find_references at a sentinel symbol's call finds its references in that repository only") {
    agents =>
      ok[FindReferencesOutput](
        agents.human,
        "find_references",
        s"""{"at":${at(billing, billingMain, billingFormatCall)}}"""
      ).map { out =>
        expect.same(List(location(billing, billingMain, billingFormatCall)), out.locations) and
          expect.same(1, out.totalCount)
      }
  }

  test("describe_symbol at a sentinel symbol's call gives its definition in that repository") {
    agents =>
      ok[DescribeSymbolOutput](
        agents.human,
        "describe_symbol",
        s"""{"at":${at(billing, billingMain, billingFormatCall)}}"""
      ).map { out =>
        expect.same(SentinelFormat, out.symbol) and
          expect.same(Some(location(billing, billingUtil, billingUtilFormat)), out.definition) and
          expect.same(Some(DefinitionPrecision.EXACT), out.definitionPrecision)
      }
  }

  test("a position with no symbol on it is an error pointing at symbols_at") { agents =>
    call[FindReferencesOutput](
      agents.human,
      "find_references",
      s"""{"at":{"repository":"$Org/billing","path":${json(MainPath)},"line":1,"column":1}}"""
    ).map(out => expect(out.left.exists(_.contains("symbols_at")), out.toString))
  }

  test("symbols_at marks a definition found in another version of the package as approximate") {
    agents =>
      for {
        old <- ok[SymbolsAtOutput](
                 agents.human,
                 "symbols_at",
                 s"""{"repository":"$Org/billing","path":${json(
                     MainPath
                   )},"line":${billingOldGreet.line + 1}}"""
               )
        exact <- ok[SymbolsAtOutput](
                   agents.human,
                   "symbols_at",
                   s"""{"repository":"$Org/consumer","path":${json(
                       appJava.path
                     )},"line":${consumerGreet1.line + 1}}"""
                 )
      } yield expect.same(
        Some(DefinitionPrecision.APPROXIMATE),
        old.occurrences.find(_.symbol == OldGreet).flatMap(_.definitionPrecision)
      ) and
        expect.same(
          Some(DefinitionPrecision.EXACT),
          exact.occurrences.find(_.symbol == LibGreet).flatMap(_.definitionPrecision)
        ) and
        expect(!old.definitionsOnly)
  }

  test("symbols_at in a release reads its occurrences, as in a branch") { agents =>
    ok[SymbolsAtOutput](
      agents.human,
      "symbols_at",
      s"""{"repository":"$Org/mylib","path":${json(
          greeterJava.path
        )},"revision":"v1.2.3","line":1,"endLine":${greeterJava.lineCount}}"""
    ).map { out =>
      expect(!out.definitionsOnly) and
        expect.same(List(LibGreeter, LibGreet), out.occurrences.map(_.symbol)) and
        expect(out.occurrences.forall(_.isDefinition)) and
        expect.same(
          Some(location(mylib, greeterJava, greetMethod)),
          out.occurrences
            .find(_.symbol == LibGreet)
            .map(o =>
              Location(
                s"$Org/mylib",
                greeterJava.path,
                out.commit,
                o.line,
                o.column,
                o.endLine,
                o.endColumn
              )
            )
        )
    }
  }

  test(
    "in a checkout, symbols_at takes and gives the checkout's lines, from the nearest indexed ancestor"
  ) { agents =>
    val onDisk = billingFormatCall.line + 2
    ok[SymbolsAtOutput](
      agents.inBilling,
      "symbols_at",
      s"""{"repository":"$Org/billing","path":${json(MainPath)},"line":$onDisk}"""
    ).map { out =>
      val format = out.occurrences.find(_.symbol == SentinelFormat)
      expect.same(billing.commitSha, out.commit) and
        expect(out.checkout) and
        expect.same(Some(onDisk), format.map(_.line)) and
        expect.same(
          Some(location(billing, billingUtil, billingUtilFormat)),
          format.flatMap(_.definition)
        )
    }
  }

  test("in a checkout, find_references at a line of the checkout finds the indexed call") {
    agents =>
      val span = billingMain.span(billingFormatCall)
      ok[FindReferencesOutput](
        agents.inBilling,
        "find_references",
        s"""{"at":{"repository":"$Org/billing","path":${json(
            MainPath
          )},"line":${span.startLine + 2},"column":${span.startCharacter + 1}}}"""
      ).map(out =>
        expect.same(List(location(billing, billingMain, billingFormatCall)), out.locations)
      )
  }

  test("find_files finds an indexed file by part of its name") { agents =>
    ok[FindFilesOutput](
      agents.human,
      "find_files",
      s"""{"repository":"$Org/billing","query":"util"}"""
    )
      .map(out =>
        expect.same(List(UtilPath), out.paths) and
          expect.same(billing.commitSha, out.commit) and
          expect(!out.truncated)
      )
  }

  test("find_files says when more files matched than the limit") { agents =>
    ok[FindFilesOutput](
      agents.human,
      "find_files",
      s"""{"repository":"$Org/billing","query":".java","limit":1}"""
    )
      .map(out => expect.same(1, out.paths.size) and expect(out.truncated))
  }

  test("list_snapshots lists a release with its tag, and the commit a checkout is answered from") {
    agents =>
      for {
        lib <- ok[ListSnapshotsOutput](
                 agents.human,
                 "list_snapshots",
                 s"""{"repository":"$Org/mylib"}"""
               )
        own <- ok[ListSnapshotsOutput](
                 agents.inBilling,
                 "list_snapshots",
                 s"""{"repository":"$Org/billing"}"""
               )
      } yield expect.same(
        List((mylib.commitSha, mylib.ref, SnapshotKind.RELEASE)),
        lib.snapshots.map(s => (s.commit, s.ref, s.kind))
      ) and
        expect(lib.snapshots.forall(_.indexedAt.isDefined)) and
        expect.same(None, lib.checkoutCommit) and
        expect.same(Some(billing.commitSha), own.checkoutCommit)
  }

  test("read_file reads the library at its release tag, numbered") { agents =>
    ok[ReadFileOutput](
      agents.human,
      "read_file",
      s"""{"repository":"$Org/mylib","path":${json(
          greeterJava.path
        )},"revision":"v1.2.3","startLine":3,"endLine":4}"""
    ).map { out =>
      expect.same(mylib.commitSha, out.commit) and
        expect.same(
          "     3\tpublic class Greeter {\n     4\t  public String greet(String name) {",
          out.content
        ) and
        expect.same(7, out.totalLines)
    }
  }

  test("read_files reads files of two repositories in one call, each in the order asked") { agents =>
    ok[ReadFilesOutput](
      agents.human,
      "read_files",
      s"""{"files":[
           |  {"repository":"$Org/billing","path":${json(billingMain.path)},"endLine":1},
           |  {"repository":"$Org/mylib","path":"nope/Missing.java","revision":"v1.2.3"},
           |  {"repository":"$Org/mylib","path":${json(greeterJava.path)},"revision":"v1.2.3",
           |   "startLine":3,"endLine":3}
           |]}""".stripMargin
    ).map { out =>
      expect.same(
        List(Some(billing.commitSha), None, Some(mylib.commitSha)),
        out.files.map(_.commit)
      ) and
        expect.same(Some("     3\tpublic class Greeter {"), out.files(2).content) and
        expect(out.files(1).error.exists(_.contains("list_files")), out.files(1).toString) and
        expect.same(Some(1), out.files(0).endLine)
    }
  }

  test("list_files lists one directory") { agents =>
    ok[ListFilesOutput](
      agents.human,
      "list_files",
      s"""{"repository":"$Org/billing","path":"src/main/java/com/acme"}"""
    )
      .map(out =>
        expect.same(Set(UtilPath, MainPath), out.entries.filterNot(_.isDirectory).map(_.path).toSet)
      )
  }

  // ADR 0015: an `internal` repository needs a signed-in human, so an agent that never ran
  // `horizon login` sees none of them.
  test("list_repositories shows the internal repositories to a human, and none anonymously") {
    agents =>
      for {
        human <-
          ok[ListRepositoriesOutput](agents.human, "list_repositories", """{"query":"acme"}""")
        anon <-
          ok[ListRepositoriesOutput](agents.anonymous, "list_repositories", """{"query":"acme"}""")
      } yield expect.same(
        repos.map(r => s"$Org/${r.name}").toSet,
        human.repositories.map(_.repository).toSet
      ) and
        expect.same(Nil, anon.repositories)
  }

  test("an unknown repository is an error the model can act on") { agents =>
    call[ReadFileOutput](agents.human, "read_file", """{"repository":"acme/nope","path":"x"}""")
      .map(out => expect(out.left.exists(_.contains("list_repositories")), out.toString))
  }

  /** `horizon mcp <words>`: parsed as the CLI parses it, then called as an agent calls it. */
  private def fromCli[O](tools: McpServerApi[IO], words: String*)(using
      schema: Schema[O]
  ): IO[O] =
    CliCommands.command.parse("mcp" +: words, env = Map.empty) match {
      case Right(CliCommand.McpCall(None, name, arguments, _)) =>
        ok[O](tools, name, smithy4s.json.Json.writeDocumentAsPrettyString(arguments))
      case other => IO.raiseError(AssertionError(s"not a tool call: $other"))
    }

  test("the CLI's find_references takes the symbol positionally") { agents =>
    fromCli[FindReferencesOutput](
      agents.human,
      "find_references",
      LibGreet,
      "--exclude-repository",
      s"$Org/consumer"
    ).map(out => expect.same(List(location(billing, billingMain, billingOldGreet)), out.locations))
  }

  test("the CLI's describe_symbol takes a position as flattened --at-* flags") { agents =>
    val span = billingMain.span(billingFormatCall)
    fromCli[DescribeSymbolOutput](
      agents.human,
      "describe_symbol",
      "--at-repository",
      s"$Org/billing",
      "--at-path",
      billingMain.path,
      "--at-line",
      (span.startLine + 1).toString,
      "--at-column",
      (span.startCharacter + 1).toString
    ).map(out => expect.same(SentinelFormat, out.symbol))
  }

  test("the CLI's symbols_at takes its required members positionally, integers parsed") { agents =>
    val line = consumerGreet1.line + 1
    fromCli[SymbolsAtOutput](
      agents.human,
      "symbols_at",
      s"$Org/consumer",
      appJava.path,
      line.toString
    ).map(out => expect(out.occurrences.exists(_.symbol == LibGreet), out.toString))
  }
}
