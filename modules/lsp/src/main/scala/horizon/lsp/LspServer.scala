package horizon.lsp

import java.nio.file.Path as JPath

import cats.effect.{Deferred, ExitCode, IO, Resource}
import cats.syntax.all.*
import io.circe.{Decoder, Encoder, Json}
import jsonrpclib.InputMessage.{NotificationMessage, RequestMessage}
import jsonrpclib.Payload
import jsonrpclib.fs2.catsMonadic
import langoustine.lsp.*
import langoustine.lsp.aliases.{Definition, TextDocumentContentChangeEvent}
import langoustine.lsp.app.LangoustineApp
import langoustine.lsp.enumerations.{MarkupKind, MessageType, SymbolKind, TextDocumentSyncKind}
import langoustine.lsp.requests.{
  CustomRequest,
  exit,
  initialize,
  shutdown,
  textDocument,
  window,
  workspace
}
import langoustine.lsp.runtime.{DocumentUri, uinteger}
import langoustine.lsp.structures.*

final case class ReadFileParams(uri: String)

/** `horizon/readFile { uri } → { text, languageId } | null`: how an editor shim opens a
  * `horizon:` location (ADR 0010; `editors/nvim` is one).
  */
object readFile
    extends CustomRequest[ReadFileParams, Option[ReadFileResult]]("horizon/readFile")(using
      Decoder.forProduct1("uri")(ReadFileParams.apply),
      Encoder.forProduct1("uri")(_.uri),
      Decoder.decodeOption(using Decoder.forProduct2("text", "languageId")(ReadFileResult.apply)),
      Encoder.encodeOption(using
        Encoder.forProduct2("text", "languageId")(r => (r.text, r.languageId))
      )
    )

/** The LSP face of [[Navigator]]: capabilities, document sync, and the conversion between
  * LSP's wire types and Horizon's. Documents are synced in full — the server only ever
  * needs a buffer's whole text to diff against its snapshot.
  */
object LspServer {

  def builder(api: HorizonApi[IO]): IO[LSPBuilder[IO]] =
    Deferred[IO, Navigator].map { ready =>
      def nav[A](use: Navigator => IO[A]): IO[A] = ready.get.flatMap(use)

      LSPBuilder
        .create[IO]
        .handleRequest(initialize) { inv =>
          val params = inv.params
          val client = inv.toClient
          for {
            repos     <- workspaceRoots(params).traverse(WorkspaceRepo.discover).map(_.flatten.distinct)
            navigator <-
              Navigator.instance(api, repos, message => show(client, MessageType.Warning, message))
            _ <- ready.complete(navigator)
          } yield InitializeResult(
            capabilities = ServerCapabilities(
              textDocumentSync = Some(TextDocumentSyncKind.Full),
              hoverProvider = Some(true),
              definitionProvider = Some(true),
              implementationProvider = Some(true),
              referencesProvider = Some(true),
              workspaceSymbolProvider = Some(true)
            ),
            serverInfo = Some(InitializeResult.ServerInfo(name = "horizon"))
          )
        }
        .handleNotification(textDocument.didOpen) { inv =>
          nav(_.opened(inv.params.textDocument.uri.value, inv.params.textDocument.text))
        }
        .handleNotification(textDocument.didChange) { inv =>
          val params = inv.params
          // Full sync: the last change carries the whole text.
          params.contentChanges.lastOption.map(TextDocumentContentChangeEvent.value) match {
            case Some(full: TextDocumentContentChangeEvent.S1) =>
              nav(_.changed(params.textDocument.uri.value, full.text))
            case _ => IO.unit
          }
        }
        .handleNotification(textDocument.didClose)(inv =>
          nav(_.closed(inv.params.textDocument.uri.value))
        )
        .handleRequest(textDocument.definition) { inv =>
          val params = inv.params
          nav(
            _.definition(
              params.textDocument.uri.value,
              line(params.position),
              character(params.position)
            )
          )
            .map(locations =>
              Option.when(locations.nonEmpty)(Definition(locations.map(toLsp).toVector))
            )
        }
        .handleRequest(textDocument.implementation) { inv =>
          val params = inv.params
          nav(
            _.implementations(
              params.textDocument.uri.value,
              line(params.position),
              character(params.position)
            )
          )
            .map(locations =>
              Option.when(locations.nonEmpty)(Definition(locations.map(toLsp).toVector))
            )
        }
        .handleRequest(textDocument.references) { inv =>
          val params = inv.params
          val client = inv.toClient
          nav(
            _.references(
              params.textDocument.uri.value,
              line(params.position),
              character(params.position)
            )
          )
            .flatTap(drained =>
              show(
                client,
                MessageType.Info,
                s"Horizon: showing the first ${HorizonApi.MaxLocations} references only."
              ).whenA(drained.truncated)
            )
            .map(drained =>
              Option.when(drained.locations.nonEmpty)(drained.locations.map(toLsp).toVector)
            )
        }
        .handleRequest(textDocument.hover) { inv =>
          val params = inv.params
          nav(
            _.hover(
              params.textDocument.uri.value,
              line(params.position),
              character(params.position)
            )
          )
            .map(_.flatMap(hoverOf))
        }
        .handleRequest(workspace.symbol) { inv =>
          val params = inv.params
          nav(_.workspaceSymbols(params.query)).map(hits => Some(hits.map(symbolOf).toVector))
        }
        .handleRequest(readFile)(inv => nav(_.readFile(inv.params.uri)))
        // Nothing to flush on shutdown; `exit` ends the stdin/stdout loop, and the process.
        .handleRequest(shutdown)(_ => IO.pure(null))
        .handleNotification(exit)(inv => inv.toClient.shutdown)
    }

  /** Runs the server over stdin/stdout until the client exits. stdout is the protocol, so
    * Langoustine's own logger is pointed at stderr first (logback already writes there).
    */
  def run(api: HorizonApi[IO]): IO[ExitCode] =
    IO(
      scribe.Logger.root
        .clearHandlers()
        .withHandler(writer = scribe.writer.SystemErrWriter)
        .replace()
    ).void *>
      builder(api).flatMap { built =>
        new LangoustineApp {
          def server(args: List[String]): Resource[IO, LSPBuilder[IO]] = Resource.pure(built)
          override def in: fs2.Stream[IO, Byte]                        = super.in.through(withPayloads)
        }.run(Nil)
      }

  /** jsonrpclib refuses any message without `params`, but LSP's `shutdown` and `exit` have
    * none, and editors send them without the field (Neovim does) — so every such message
    * is given an empty object before it reaches the dispatcher, which `Unit` decodes from.
    * Without this, `shutdown` is answered with an error and `exit` never ends the process.
    */
  private def withPayloads: fs2.Pipe[IO, Byte, Byte] =
    _.through(jsonrpclib.fs2.lsp.decodeMessages[IO])
      .evalMapFilter {
        case Right(RequestMessage(method, id, None)) =>
          IO.pure(Some(RequestMessage(method, id, Some(Payload(Json.obj())))))
        case Right(NotificationMessage(method, None)) =>
          IO.pure(Some(NotificationMessage(method, Some(Payload(Json.obj())))))
        case Right(message) => IO.pure(Some(message))
        case Left(error)    => IO(scribe.warn(s"unreadable message from the client: $error")).as(None)
      }
      .through(jsonrpclib.fs2.lsp.encodeMessages[IO])

  private def workspaceRoots(params: InitializeParams): List[JPath] = {
    val folders = params.workspaceFolders.toList.flatten.map(_.uri.value)
    val root    = params.rootUri.map(_.value).toList
    (if folders.nonEmpty then folders else root).flatMap(Navigator.filePath)
  }

  private def show(client: Communicate[IO], kind: MessageType, message: String): IO[Unit] =
    client.notification(window.showMessage, ShowMessageParams(kind, message))

  private def line(position: Position): Int      = position.line.value
  private def character(position: Position): Int = position.character.value

  private def toLsp(location: RemoteLocation): Location =
    Location(
      DocumentUri(location.uri.render),
      Range(
        Position(uinteger(location.range.startLine), uinteger(location.range.startCharacter)),
        Position(uinteger(location.range.endLine), uinteger(location.range.endCharacter))
      )
    )

  private def hoverOf(info: HoverInfo): Option[Hover] = {
    val signature = info.signature.orElse(info.displayName).map(s => s"```\n$s\n```")
    val parts     = signature.toList ++ info.documentation.filter(_.trim.nonEmpty)
    Option.when(parts.nonEmpty)(
      Hover(MarkupContent(MarkupKind.Markdown, parts.mkString("\n\n---\n\n")))
    )
  }

  private def symbolOf(hit: SymbolHit): SymbolInformation =
    SymbolInformation(
      location = toLsp(hit.location),
      name = hit.displayName.getOrElse(hit.location.path),
      kind = hit.kind.flatMap(ScipKinds.get).getOrElse(SymbolKind.Variable),
      containerName = Some(hit.location.repo.render)
    )

  /** SCIP's `SymbolInformation.Kind` numbers → LSP's `SymbolKind`, for the kinds scip-java
    * emits; anything else shows as a variable.
    */
  private val ScipKinds: Map[Int, SymbolKind] = Map(
    7  -> SymbolKind.Class,
    8  -> SymbolKind.Constant,
    9  -> SymbolKind.Constructor,
    11 -> SymbolKind.Enum,
    12 -> SymbolKind.EnumMember,
    15 -> SymbolKind.Field,
    17 -> SymbolKind.Function,
    21 -> SymbolKind.Interface,
    26 -> SymbolKind.Method,
    29 -> SymbolKind.Module,
    30 -> SymbolKind.Namespace,
    33 -> SymbolKind.Object,
    35 -> SymbolKind.Package,
    41 -> SymbolKind.Property,
    49 -> SymbolKind.Struct,
    53 -> SymbolKind.Interface,
    54 -> SymbolKind.Class,
    55 -> SymbolKind.Class,
    58 -> SymbolKind.TypeParameter
  )
}
