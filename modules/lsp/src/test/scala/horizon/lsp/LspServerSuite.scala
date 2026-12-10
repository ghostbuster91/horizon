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

  /** `slow` is how long a symbol search takes. */
  private final class FixedApi(slow: FiniteDuration) extends HorizonApi[IO] {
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
    def trees(
        repo: RepoSlug,
        revision: String,
        paths: List[String]
    ): IO[Option[List[TreeListing]]] =
      IO.pure(
        Option.when(revision == Sha)(
          paths.map(path =>
            TreeListing(
              path,
              if path.isEmpty then List(TreeEntry("src", isDirectory = true))
              else List(TreeEntry(s"$path/Lib.scala", isDirectory = false))
            )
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
      IO.sleep(slow)
        .as(
          List(
            SymbolHit(
              Some("Lib"),
              Some(7),
              RemoteLocation(Library, "src/Lib.scala", Sha, RemoteRange(0, 7, 0, 10))
            )
          )
        )
    def searchText(query: TextQuery): IO[TextHits] =
      IO.pure(
        TextHits(
          List(
            TextHit(
              RemoteLocation(Library, "conf/app.conf", Sha, RemoteRange(2, 8, 2, 8)),
              s"topic = ${query.query}"
            )
          ),
          truncated = true,
          fileCount = 1
        )
      )
    def files(repo: RepoSlug, revision: Option[String], paths: List[String]): IO[SnapshotFiles] =
      IO.pure(
        if revision.isEmpty then
          SnapshotFiles.Found(Sha, Map("src/Lib.scala" -> FileText("object Lib\n", Some("Scala"))))
        else SnapshotFiles.NoSnapshot
      )
    def findFiles(
        repo: RepoSlug,
        revision: Option[String],
        query: String,
        first: Int
    ): IO[Option[SnapshotPaths]] =
      IO.pure(Option.when(revision.isEmpty)(SnapshotPaths(Sha, List("src/Lib.scala"))))
  }

  private val Api = FixedApi(Duration.Zero)

  private def frame(json: String): String =
    s"Content-Length: ${json.getBytes(UTF_8).length}\r\n\r\n$json"

  /** An editor: `send` writes a message, `reply(id)` waits for that request's response. */
  private final class Editor(in: Queue[IO, String], out: Queue[IO, Json]) {
    def send(json: String): IO[Unit] = in.offer(frame(json))

    /** The next message from the server, whatever it is. */
    def next: IO[Json] = out.take.timeout(10.seconds)

    /** A response, not a request of the server's that happens to have the same id. */
    def reply(id: Int): IO[Json] =
      next.iterateUntil(json =>
        json.hcursor.get[Int]("id").toOption.contains(id) && !json.hcursor
          .downField("method")
          .succeeded
      )

    def request(id: Int, method: String, params: String): IO[Json] =
      send(s"""{"jsonrpc":"2.0","id":$id,"method":"$method","params":$params}""") *> reply(id)
  }

  /** Runs the server against an [[Editor]] and returns the server's exit code. */
  private def session[A](drive: Editor => IO[A]): IO[(A, ExitCode)] =
    sessionWith(Api)(drive)

  private def sessionWith[A](api: HorizonApi[IO])(drive: Editor => IO[A]): IO[(A, ExitCode)] =
    for {
      in   <- Queue.unbounded[IO, String]
      out  <- Queue.unbounded[IO, Json]
      input = fs2.Stream.fromQueueUnterminated(in).through(fs2.text.utf8.encode)
      sink  = (bytes: fs2.Stream[IO, Byte]) =>
               bytes.through(jsonrpclib.fs2.lsp.decodePayloads[IO]).foreach(p => out.offer(p.data))
      server <- LspServer.serve(api, input, sink).start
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

  test(
    "horizon/listAncestors lists every directory above a file, and null for a snapshot Horizon lacks"
  ) {
    val root = s"horizon://acme/lib@$Sha/"
    session { editor =>
      for {
        _      <- editor.request(1, "initialize", Initialize)
        listed <- editor.request(2, "horizon/listAncestors", s"""{"uri":"$InLib"}""")
        absent <- editor.request(
                    3,
                    "horizon/listAncestors",
                    s"""{"uri":"horizon://acme/lib@${"e" * 40}/src/A.scala"}"""
                  )
        _ <- editor.send("""{"jsonrpc":"2.0","id":4,"method":"shutdown"}""") *> editor.reply(4)
        _ <- editor.send("""{"jsonrpc":"2.0","method":"exit"}""")
      } yield (listed, absent)
    }.map { case ((listed, absent), _) =>
      def entry(uri: String, name: String, isDirectory: Boolean): Json =
        Json.obj(
          "uri"         -> Json.fromString(uri),
          "name"        -> Json.fromString(name),
          "isDirectory" -> Json.fromBoolean(isDirectory)
        )
      expect.same(
        Some(
          Json.arr(
            Json.obj(
              "uri"     -> Json.fromString(root),
              "entries" -> Json.arr(entry(s"${root}src/", "src", isDirectory = true))
            ),
            Json.obj(
              "uri"     -> Json.fromString(s"${root}src/"),
              "entries" -> Json.arr(entry(InLib, "Lib.scala", isDirectory = false))
            )
          )
        ),
        result(listed).downField("directories").focus
      ) and expect.same(Some(Json.Null), result(absent).focus)
    }
  }

  test("horizon/searchText and horizon/readFiles, and a refused query is invalid params") {
    session { editor =>
      for {
        _     <- editor.request(1, "initialize", Initialize)
        found <- editor.request(
                   2,
                   "horizon/searchText",
                   """{"query":"orders","excludeRepository":"acme/app"}"""
                 )
        short <- editor.request(3, "horizon/searchText", """{"query":"ab"}""")
        files <- editor.request(
                   4,
                   "horizon/readFiles",
                   """{"files":[{"repository":"acme/lib","path":"src/Lib.scala"},{"repository":"acme/lib","path":"src/Lib.scala","revision":"v1"}]}"""
                 )
        _ <- editor.send("""{"jsonrpc":"2.0","id":5,"method":"shutdown"}""") *> editor.reply(5)
        _ <- editor.send("""{"jsonrpc":"2.0","method":"exit"}""")
      } yield (found, short, files)
    }.map { case ((found, short, files), _) =>
      val hit = s"horizon://acme/lib@$Sha/conf/app.conf"
      expect.same(
        Some(
          Json.obj(
            "matches" -> Json.arr(
              Json.obj(
                "location" -> Json.obj(
                  "uri"   -> Json.fromString(hit),
                  "range" -> Json.obj(
                    "start" -> Json.obj("line" -> Json.fromInt(2), "character" -> Json.fromInt(8)),
                    "end"   -> Json.obj("line" -> Json.fromInt(2), "character" -> Json.fromInt(8))
                  )
                ),
                "snippet" -> Json.fromString("topic = orders")
              )
            ),
            "truncated" -> Json.True,
            "fileCount" -> Json.fromInt(1)
          )
        ),
        result(found).focus
      ) and
        expect.same(Some(-32602), short.hcursor.downField("error").get[Int]("code").toOption) and
        expect.same(
          Some(
            Json.arr(
              Json.obj(
                "repository" -> Json.fromString("acme/lib"),
                "path"       -> Json.fromString("src/Lib.scala"),
                "uri"        -> Json.fromString(InLib),
                "commit"     -> Json.fromString(Sha),
                "text"       -> Json.fromString("object Lib\n"),
                "languageId" -> Json.fromString("scala")
              ),
              Json.obj(
                "repository" -> Json.fromString("acme/lib"),
                "path"       -> Json.fromString("src/Lib.scala"),
                "error"      -> Json.fromString("Horizon has no snapshot of acme/lib at v1")
              )
            )
          ),
          result(files).downField("files").focus
        )
    }
  }

  test(
    "horizon/findFiles finds files by path, answers null for a snapshot Horizon lacks, and a refused query is invalid params"
  ) {
    session { editor =>
      for {
        _     <- editor.request(1, "initialize", Initialize)
        found <- editor.request(
                   2,
                   "horizon/findFiles",
                   """{"repository":"acme/lib","query":"Lib"}"""
                 )
        absent <- editor.request(
                    3,
                    "horizon/findFiles",
                    """{"repository":"acme/lib","query":"Lib","revision":"v1"}"""
                  )
        short <- editor.request(4, "horizon/findFiles", """{"repository":"acme/lib","query":"L"}""")
        _     <- editor.send("""{"jsonrpc":"2.0","id":5,"method":"shutdown"}""") *> editor.reply(5)
        _     <- editor.send("""{"jsonrpc":"2.0","method":"exit"}""")
      } yield (found, absent, short)
    }.map { case ((found, absent, short), _) =>
      expect.same(
        Some(
          Json.obj(
            "commit" -> Json.fromString(Sha),
            "files"  -> Json.arr(
              Json.obj(
                "uri"  -> Json.fromString(InLib),
                "path" -> Json.fromString("src/Lib.scala")
              )
            ),
            "truncated" -> Json.False
          )
        ),
        result(found).focus
      ) and
        expect.same(Some(Json.Null), result(absent).focus) and
        expect.same(Some(-32602), short.hcursor.downField("error").get[Int]("code").toOption)
    }
  }

  test("a request waiting on Horizon reports work-done progress, begun and ended") {
    val initialize =
      """{"processId":null,"rootUri":null,"capabilities":{"window":{"workDoneProgress":true}}}"""

    /** Messages up to and including the response to `id`. */
    def until(editor: Editor, id: Int, seen: Vector[Json]): IO[Vector[Json]] =
      editor.next.flatMap { json =>
        val c = json.hcursor
        if c.downField("method").focus.contains(Json.fromString("window/workDoneProgress/create"))
        then
          // Answer the server's request, as the editor does.
          editor.send(
            s"""{"jsonrpc":"2.0","id":${c.downField("id").focus.get.noSpaces},"result":null}"""
          ) *>
            until(editor, id, seen :+ json)
        else if c.get[Int]("id").toOption.contains(id) && !c.downField("method").succeeded then
          IO.pure(seen :+ json)
        else until(editor, id, seen :+ json)
      }

    sessionWith(FixedApi(500.millis)) { editor =>
      for {
        _ <- editor.request(1, "initialize", initialize)
        _ <- editor.send(
               """{"jsonrpc":"2.0","id":2,"method":"workspace/symbol","params":{"query":"Lib"}}"""
             )
        seen <- until(editor, 2, Vector.empty)
        _    <- editor.send("""{"jsonrpc":"2.0","id":3,"method":"shutdown"}""") *> editor.reply(3)
        _    <- editor.send("""{"jsonrpc":"2.0","method":"exit"}""")
      } yield seen
    }.map { case (seen, _) =>
      def method(json: Json): Option[String] = json.hcursor.get[String]("method").toOption
      val created                            = seen.find(method(_).contains("window/workDoneProgress/create"))
      val token                              = created.flatMap(_.hcursor.downField("params").downField("token").focus)
      val progress                           =
        seen.filter(method(_).contains("$/progress")).map(_.hcursor.downField("params"))
      expect(token.isDefined) and
        expect.same(
          List(Some("begin"), Some("end")),
          progress.map(_.downField("value").get[String]("kind").toOption).toList
        ) and
        expect(progress.forall(_.downField("token").focus == token)) and
        expect.same(
          Some("searching symbols"),
          progress.headOption.flatMap(_.downField("value").get[String]("message").toOption)
        ) and
        // The answer comes after the progress ended.
        expect(seen.lastOption.exists(_.hcursor.downField("result").succeeded))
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
