package horizon.cli

import scala.concurrent.duration.*

import cats.effect.unsafe.IORuntime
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
import horizon.client.GraphQLClient
import horizon.mcp.tools.*
import horizon.mcp.{AgentTools, McpServer, ServerInfo}

/** `horizon mcp`'s tools against a real Horizon: the cross-repository fixture ingested by
  * the real worker, the api's GraphQL routes served by ember over real HTTP with exactly
  * the persisted queries the api registers, and the agent asking as a human with an `hzs_`
  * session, the way `horizon login` leaves it. Only stdio is left out — `McpStdioSuite`
  * covers the transport; what this adds is that every tool's query runs by hash, through
  * the ACL, and the tools read the real answers correctly.
  */
object McpEndToEndSuite extends IOSuite {

  private given IORuntime = IORuntime.global

  /** The tools as a human sees them, and as an anonymous caller does. */
  final case class Agents(human: McpServerApi[IO], anonymous: McpServerApi[IO])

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
      agent(GraphQLClient.instance(client, base, None))
    )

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

  private def agent(graphql: GraphQLClient[IO]): McpServerApi[IO] =
    McpServer
      .instance(AgentTools.instance(graphql), ServerInfo("horizon", "test", None))(using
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
        expect.same(Some("Greeter"), hit.flatMap(_.displayName))
    }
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
      .map(out => expect(out.left.exists(_.contains("symbols_at")), out.toString))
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

  // Spec §5: `internal` (like `public`) needs no per-user check, so a caller without a
  // session sees the same; only `private` repositories are filtered.
  test("list_repositories shows the internal repositories, to a human and anonymously alike") {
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
        expect.same(human.repositories, anon.repositories)
  }

  test("an unknown repository is an error the model can act on") { agents =>
    call[ReadFileOutput](agents.human, "read_file", """{"repository":"acme/nope","path":"x"}""")
      .map(out => expect(out.left.exists(_.contains("list_repositories")), out.toString))
  }
}
