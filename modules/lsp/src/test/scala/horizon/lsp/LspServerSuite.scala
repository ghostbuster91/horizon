package horizon.lsp

import java.nio.charset.StandardCharsets.UTF_8

import scala.concurrent.duration.*

import cats.effect.std.Queue
import cats.effect.{ExitCode, IO}
import io.circe.Json
import weaver.SimpleIOSuite

import horizon.client.RepoSlug

/** The server as an editor drives it: Content-Length frames over stdin/stdout. What is
  * under test is the wire — capabilities, the `null` results LSP allows, Horizon's own
  * `horizon/readFile`, the `shutdown`/`exit` handshake — with a fixed [[HorizonApi]]
  * behind [[Navigator]], whose own rules `NavigatorSuite` covers.
  */
object LspServerSuite extends SimpleIOSuite {

  private val Library = RepoSlug("acme", "lib")
  private val Sha     = "f" * 40
  private val InLib   = HorizonUri(Library, Sha, "src/Lib.scala").render

  private object Api extends HorizonApi[IO] {
    def viewer: IO[String]                                                         = IO.pure("t")
    def nearestSnapshot(repo: RepoSlug, commits: List[String]): IO[Option[String]] = IO.pure(None)
    def documentText(doc: DocumentRef): IO[Option[FileText]]                       =
      IO.pure(Some(FileText("object Lib\n", Some("Scala"))))
    def tree(repo: RepoSlug, revision: String, path: Option[String]): IO[Option[List[TreeEntry]]] =
      IO.pure(
        Option.when(revision == Sha)(
          List(
            TreeEntry("src/Lib.scala", isDirectory = false),
            TreeEntry("src/main", isDirectory = true)
          )
        )
      )
    def definition(doc: DocumentRef, line: Int, character: Int): IO[List[RemoteLocation]] =
      IO.pure(Nil)
    def references(
        doc: DocumentRef,
        line: Int,
        character: Int,
        exclude: Option[RepoSlug]
    ): IO[Drained] = IO.pure(Drained(Nil, truncated = false))
    def implementations(
        doc: DocumentRef,
        line: Int,
        character: Int,
        exclude: Option[RepoSlug]
    ): IO[Drained]                                                                = IO.pure(Drained(Nil, truncated = false))
    def hover(doc: DocumentRef, line: Int, character: Int): IO[Option[HoverInfo]] =
      IO.pure(Some(HoverInfo(Some("greet"), Some("def greet(): Unit"), List("Greets."))))
    def searchSymbols(query: String, first: Int): IO[List[SymbolHit]] =
      IO.pure(
        List(
          SymbolHit(
            Some("Lib"),
            Some(7),
            RemoteLocation(Library, "src/Lib.scala", Sha, RemoteRange(0, 7, 0, 10))
          )
        )
      )
  }

  private def frame(json: String): String =
    s"Content-Length: ${json.getBytes(UTF_8).length}\r\n\r\n$json"

  /** An editor: `send` writes a message, `reply(id)` waits for that request's response. */
  private final class Editor(in: Queue[IO, String], out: Queue[IO, Json]) {
    def send(json: String): IO[Unit] = in.offer(frame(json))

    def reply(id: Int): IO[Json] =
      out.take
        .iterateUntil(_.hcursor.get[Int]("id").toOption.contains(id))
        .timeout(10.seconds)

    def request(id: Int, method: String, params: String): IO[Json] =
      send(s"""{"jsonrpc":"2.0","id":$id,"method":"$method","params":$params}""") *> reply(id)
  }

  /** Runs the server against an [[Editor]] and returns the server's exit code. */
  private def session[A](drive: Editor => IO[A]): IO[(A, ExitCode)] =
    for {
      in   <- Queue.unbounded[IO, String]
      out  <- Queue.unbounded[IO, Json]
      input = fs2.Stream.fromQueueUnterminated(in).through(fs2.text.utf8.encode)
      sink  = (bytes: fs2.Stream[IO, Byte]) =>
               bytes.through(jsonrpclib.fs2.lsp.decodePayloads[IO]).foreach(p => out.offer(p.data))
      server <- LspServer.serve(Api, input, sink).start
      result <- drive(Editor(in, out))
      code   <- server.joinWithNever.timeout(10.seconds)
    } yield (result, code)

  private val Initialize =
    """{"processId":null,"rootUri":null,"capabilities":{}}"""

  private def at(uri: String): String =
    s"""{"textDocument":{"uri":"$uri"},"position":{"line":0,"character":8}}"""

  private def result(json: Json): io.circe.ACursor = json.hcursor.downField("result")

  test("a session: capabilities, null and real hovers, horizon/readFile, symbols, a clean exit") {
    session { editor =>
      for {
        init    <- editor.request(1, "initialize", Initialize)
        _       <- editor.send("""{"jsonrpc":"2.0","method":"initialized","params":{}}""")
        local   <- editor.request(2, "textDocument/hover", at("file:///nowhere/App.scala"))
        remote  <- editor.request(3, "textDocument/hover", at(InLib))
        file    <- editor.request(4, "horizon/readFile", s"""{"uri":"$InLib"}""")
        symbols <- editor.request(5, "workspace/symbol", """{"query":"Lib"}""")
        // Without `params`, as Neovim sends both.
        _ <- editor.send("""{"jsonrpc":"2.0","id":6,"method":"shutdown"}""") *> editor.reply(6)
        _ <- editor.send("""{"jsonrpc":"2.0","method":"exit"}""")
      } yield (init, local, remote, file, symbols)
    }.map { case ((init, local, remote, file, symbols), code) =>
      val caps = result(init).downField("capabilities")
      expect.same(Some(1), caps.get[Int]("textDocumentSync").toOption) and
        expect.same(Some(true), caps.get[Boolean]("hoverProvider").toOption) and
        expect.same(
          Some("horizon"),
          result(init).downField("serverInfo").get[String]("name").toOption
        ) and
        expect.same(Some(Json.Null), result(local).focus) and
        expect.same(
          Some("markdown"),
          result(remote).downField("contents").get[String]("kind").toOption
        ) and
        expect(
          result(remote)
            .downField("contents")
            .get[String]("value")
            .toOption
            .exists(_.contains("def greet(): Unit"))
        ) and
        expect.same(Some("object Lib\n"), result(file).get[String]("text").toOption) and
        expect.same(Some("scala"), result(file).get[String]("languageId").toOption) and
        expect.same(
          Some(List("Lib")),
          result(symbols)
            .as[List[Json]]
            .toOption
            .map(_.flatMap(_.hcursor.get[String]("name").toOption))
        ) and
        expect.same(Some(5), result(symbols).downArray.get[Int]("kind").toOption) and
        expect.same(ExitCode.Success, code)
    }
  }

  test("a workspace file outside any indexed repository answers with empty lists") {
    session { editor =>
      for {
        _    <- editor.request(1, "initialize", Initialize)
        defs <- editor.request(2, "textDocument/definition", at("file:///nowhere/App.scala"))
        refs <- editor.request(
                  3,
                  "textDocument/references",
                  """{"textDocument":{"uri":"file:///nowhere/App.scala"},"position":{"line":0,"character":1},"context":{"includeDeclaration":false}}"""
                )
        _ <- editor.send("""{"jsonrpc":"2.0","id":4,"method":"shutdown"}""") *> editor.reply(4)
        _ <- editor.send("""{"jsonrpc":"2.0","method":"exit"}""")
      } yield (defs, refs)
    }.map { case ((defs, refs), _) =>
      expect.same(Some(Json.arr()), result(defs).focus) and expect.same(
        Some(Json.arr()),
        result(refs).focus
      )
    }
  }

  test("horizon/listFiles lists a directory, and answers null for a snapshot Horizon lacks") {
    val src = s"horizon://acme/lib@$Sha/src/"
    session { editor =>
      for {
        _      <- editor.request(1, "initialize", Initialize)
        listed <- editor.request(2, "horizon/listFiles", s"""{"uri":"$src"}""")
        absent <- editor.request(
                    3,
                    "horizon/listFiles",
                    s"""{"uri":"horizon://acme/lib@${"e" * 40}/src/"}"""
                  )
        _ <- editor.send("""{"jsonrpc":"2.0","id":4,"method":"shutdown"}""") *> editor.reply(4)
        _ <- editor.send("""{"jsonrpc":"2.0","method":"exit"}""")
      } yield (listed, absent)
    }.map { case ((listed, absent), _) =>
      expect.same(
        Some(
          Json.arr(
            Json.obj(
              "uri"         -> Json.fromString(s"${src}main/"),
              "name"        -> Json.fromString("main"),
              "isDirectory" -> Json.True
            ),
            Json.obj(
              "uri"         -> Json.fromString(InLib),
              "name"        -> Json.fromString("Lib.scala"),
              "isDirectory" -> Json.False
            )
          )
        ),
        result(listed).downField("entries").focus
      ) and expect.same(Some(Json.Null), result(absent).focus)
    }
  }

  test("exit without shutdown is an error exit, as LSP asks") {
    session(editor =>
      editor.request(1, "initialize", Initialize) *> editor.send(
        """{"jsonrpc":"2.0","method":"exit"}"""
      )
    )
      .map { case (_, code) => expect.same(ExitCode.Error, code) }
  }

  test("an unknown request is answered with method-not-found, and the session goes on") {
    session { editor =>
      for {
        unknown <- editor.request(1, "textDocument/rename", "{}")
        _       <- editor.send("""{"jsonrpc":"2.0","id":2,"method":"shutdown"}""") *> editor.reply(2)
        _       <- editor.send("""{"jsonrpc":"2.0","method":"exit"}""")
      } yield unknown
    }.map { case (unknown, code) =>
      expect.same(Some(-32601), unknown.hcursor.downField("error").get[Int]("code").toOption) and
        expect.same(ExitCode.Success, code)
    }
  }

  test("shutdown, exit, and immediate stdin EOF exits cleanly with 0") {
    val frames = List(
      s"""{"jsonrpc":"2.0","id":1,"method":"initialize","params":$Initialize}""",
      """{"jsonrpc":"2.0","id":2,"method":"shutdown"}""",
      """{"jsonrpc":"2.0","method":"exit"}"""
    )
    // Wait for initialize + shutdown replies, then send exit and immediately close stdin.
    for {
      in   <- Queue.unbounded[IO, Option[String]]
      out  <- Queue.unbounded[IO, Json]
      input = fs2.Stream.fromQueueNoneTerminated(in).through(fs2.text.utf8.encode)
      sink  = (bytes: fs2.Stream[IO, Byte]) =>
               bytes.through(jsonrpclib.fs2.lsp.decodePayloads[IO]).foreach(p => out.offer(p.data))
      server <- LspServer.serve(Api, input, sink).start
      _      <- in.offer(Some(frame(frames(0))))
      _      <- out.take.iterateUntil(_.hcursor.get[Int]("id").toOption.contains(1)).timeout(10.seconds)
      _      <- in.offer(Some(frame(frames(1))))
      _      <- out.take.iterateUntil(_.hcursor.get[Int]("id").toOption.contains(2)).timeout(10.seconds)
      _      <- in.offer(Some(frame(frames(2))))
      _      <- in.offer(None)
      code   <- server.joinWithNever.timeout(10.seconds)
    } yield expect.same(ExitCode.Success, code)
  }

  test("requests before initialize fail with -32002 and requests after shutdown fail with -32600") {
    session { editor =>
      for {
        beforeInit <- editor.request(1, "workspace/symbol", """{"query":"Lib"}""")
        _          <- editor.request(2, "initialize", Initialize)
        _          <- editor.send("""{"jsonrpc":"2.0","id":3,"method":"shutdown"}""") *> editor.reply(3)
        afterStop  <- editor.request(4, "workspace/symbol", """{"query":"Lib"}""")
        _          <- editor.send("""{"jsonrpc":"2.0","method":"exit"}""")
      } yield (beforeInit, afterStop)
    }.map { case ((beforeInit, afterStop), code) =>
      expect.same(Some(-32002), beforeInit.hcursor.downField("error").get[Int]("code").toOption) and
        expect.same(
          Some(-32600),
          afterStop.hcursor.downField("error").get[Int]("code").toOption
        ) and
        expect.same(ExitCode.Success, code)
    }
  }
}
