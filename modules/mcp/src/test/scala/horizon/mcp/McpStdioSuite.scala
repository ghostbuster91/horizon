package horizon.mcp

import scala.concurrent.duration.*

import cats.effect.IO
import cats.effect.std.Queue
import cats.syntax.all.*
import io.circe.parser.parse
import io.circe.{Json, JsonObject}
import weaver.SimpleIOSuite

import horizon.mcp.tools.HorizonTools

/** A session as a client drives it: one JSON-RPC message per line in, one per line out. */
object McpStdioSuite extends SimpleIOSuite {

  private val api = StubGraphQL { case ("McpRepositories", _: JsonObject) =>
    """{"repositories":{"nodes":[{"owner":"sbt","name":"zinc","defaultBranch":"develop","visibility":"PUBLIC"}]}}"""
  }

  private val server =
    McpServer.instance(
      AgentTools.instance(api, None),
      ServerInfo("horizon", "test", Some("hello"))
    )(using
      HorizonTools
    )

  /** Sends `lines`, keeps stdin open (a closed stdin ends the session), and returns the
    * first `expected` messages the server writes.
    */
  private def session(lines: List[String], expected: Int): IO[List[Json]] =
    for {
      srv  <- IO.fromEither(server.left.map(IllegalStateException(_)))
      out  <- Queue.unbounded[IO, String]
      input =
        fs2.Stream.emits(lines.map(_ + "\n")).through(fs2.text.utf8.encode) ++ fs2.Stream.never[IO]
      sink = (bytes: fs2.Stream[IO, Byte]) =>
               bytes
                 .through(fs2.text.utf8.decode)
                 .through(fs2.text.lines)
                 .filter(_.nonEmpty)
                 .foreach(out.offer)
      got <- McpStdio
               .serve(srv, input, sink)
               .background
               .use(_ => List.fill(expected)(out.take).sequence.timeout(10.seconds))
      json <- got.traverse(line => IO.fromEither(parse(line)))
    } yield json

  private def byId(messages: List[Json], id: Int): Option[Json] =
    messages.find(_.hcursor.get[Int]("id").toOption.contains(id))

  test("initialize, list the tools, call one, ping without params") {
    val lines = List(
      """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"0"}}}""",
      """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
      "",
      """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
      """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"list_repositories","arguments":{"query":"zinc"}}}""",
      """{"jsonrpc":"2.0","id":4,"method":"ping"}"""
    )
    session(lines, 4).map { messages =>
      val init  = byId(messages, 1).map(_.hcursor.downField("result"))
      val tools = byId(messages, 2).flatMap(
        _.hcursor.downField("result").downField("tools").as[List[Json]].toOption
      )
      val call = byId(messages, 3).map(_.hcursor.downField("result"))
      expect.same(Some("2025-06-18"), init.flatMap(_.get[String]("protocolVersion").toOption)) and
        expect.same(Some("hello"), init.flatMap(_.get[String]("instructions").toOption)) and
        expect.same(
          Some(
            List(
              "describe_symbol",
              "find_dependents",
              "find_files",
              "find_implementations",
              "find_references",
              "list_files",
              "list_repositories",
              "list_snapshots",
              "read_file",
              "read_files",
              "search_symbols",
              "search_text",
              "symbols_at"
            )
          ),
          tools.map(_.flatMap(_.hcursor.get[String]("name").toOption).sorted)
        ) and
        expect.same(
          Some("sbt/zinc"),
          call.flatMap(
            _.downField("structuredContent")
              .downField("repositories")
              .downArray
              .get[String]("repository")
              .toOption
          )
        ) and
        expect.same(
          Some("text"),
          call.flatMap(_.downField("content").downArray.get[String]("type").toOption)
        ) and
        expect(call.flatMap(_.get[Option[Boolean]]("isError").toOption).flatten.isEmpty) and
        expect.same(
          Some(Json.obj()),
          byId(messages, 4).flatMap(_.hcursor.downField("result").focus)
        )
    }
  }

  test("bad arguments are a tool error the model can read; an unknown tool is a protocol error") {
    val lines = List(
      """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"read_file","arguments":{"path":"x"}}}""",
      """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"nope","arguments":{}}}""",
      """not json"""
    )
    session(lines, 3).map { messages =>
      val bad = byId(messages, 1).map(_.hcursor.downField("result"))
      expect.same(Some(true), bad.flatMap(_.get[Boolean]("isError").toOption)) and
        expect(
          bad
            .flatMap(_.downField("content").downArray.get[String]("text").toOption)
            .exists(_.contains("repository"))
        ) and
        expect(
          byId(messages, 2)
            .flatMap(_.hcursor.downField("error").get[Int]("code").toOption)
            .contains(-32602)
        ) and
        expect(
          messages.exists(m =>
            m.hcursor
              .downField("error")
              .succeeded && m.hcursor.get[Json]("id").toOption.forall(_.isNull)
          )
        )
    }
  }

  test("closing stdin drains in-flight responses before serve exits") {
    val lines = List(
      """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_repositories","arguments":{"query":"zinc"}}}""",
      """{"jsonrpc":"2.0","id":2,"method":"ping"}"""
    )
    for {
      srv <- IO.fromEither(server.left.map(IllegalStateException(_)))
      out <- Queue.unbounded[IO, String]
      // Note: finite stream that closes immediately after the two requests (no Stream.never).
      input = fs2.Stream.emits(lines.map(_ + "\n")).through(fs2.text.utf8.encode)
      sink  = (bytes: fs2.Stream[IO, Byte]) =>
               bytes
                 .through(fs2.text.utf8.decode)
                 .through(fs2.text.lines)
                 .filter(_.nonEmpty)
                 .foreach(out.offer)
      _        <- McpStdio.serve(srv, input, sink).timeout(10.seconds)
      drained  <- out.tryTakeN(None)
      messages <- drained.traverse(line => IO.fromEither(parse(line)))
    } yield expect.same(Set(1, 2), messages.flatMap(_.hcursor.get[Int]("id").toOption).toSet)
  }

  test("an unsupported protocol version is answered with the newest supported one") {
    IO.pure(
      expect.same(McpServer.SupportedProtocolVersions.head, McpServer.negotiate("1999-01-01"))
    )
  }
}
