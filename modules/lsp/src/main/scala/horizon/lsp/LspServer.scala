package horizon.lsp

import java.nio.file.Path as JPath

import _root_.lsp.*
import cats.effect.std.Console
import cats.effect.{Deferred, ExitCode, IO, Ref}
import cats.syntax.all.*
import io.circe.{Codec, Decoder, Encoder, Json}
import jsonrpclib.fs2.given
import jsonrpclib.fs2.{CancelTemplate, FS2Channel}
import jsonrpclib.smithy4sinterop.{ClientStub, ServerEndpoints}
import jsonrpclib.{CallId, Message, ProtocolError}
import smithy4s.Nullable

import horizon.client.WorkspaceRepo
import horizon.lsp.protocol.*

/** The LSP face of [[Navigator]]: capabilities, document sync, and the conversion between
  * LSP's wire types and Horizon's. Documents are synced in full — the server only ever
  * needs a buffer's whole text to diff against its snapshot.
  *
  * The protocol is `horizon-lsp.smithy`: lsp-smithy's LSP model, served by jsonrpclib
  * (ADR 0012). `HorizonLanguageServer` is what this answers, `HorizonLanguageClient` what it
  * calls on the editor.
  */
object LspServer {

  /** Runs the server over stdin/stdout until the editor sends `exit` or closes stdin.
    * stdout is the protocol; diagnostics go to stderr.
    */
  def run(api: HorizonApi[IO]): IO[ExitCode] =
    serve(api, fs2.io.stdin[IO](4096), fs2.io.stdout[IO])

  def serve(
      api: HorizonApi[IO],
      input: fs2.Stream[IO, Byte],
      output: fs2.Pipe[IO, Byte, Nothing]
  ): IO[ExitCode] =
    (Deferred[IO, Navigator], Deferred[IO, ExitCode], Ref.of[IO, Boolean](false)).flatMapN {
      (ready, exited, shutDown) =>
        FS2Channel.resource[IO](cancelTemplate = Some(cancelRequest)).use { channel =>
          for {
            client <-
              IO.fromEither(ClientStub(HorizonLanguageClient, channel).left.map(unsupported))
            server     = handlers(api, client, ready, exited, shutDown)
            endpoints <- IO.fromEither(ServerEndpoints(server).left.map(unsupported))
            code      <- channel.withEndpoints(endpoints).use { _ =>
                      val in = input
                        .through(jsonrpclib.fs2.lsp.decodeMessages[IO])
                        .through(logUnreadable)
                        .through(channel.inputOrBounce)
                        .compile
                        .drain
                      val out = channel.output
                        .through(jsonrpclib.fs2.lsp.encodeMessages[IO])
                        .through(output)
                        .compile
                        .drain
                      // stdin closing without `exit` is the editor going away: an error
                      // exit, as for an `exit` without `shutdown`.
                      IO.race(IO.race(in, exited.get), out).map {
                        case Left(Right(code)) => code
                        case _                 => ExitCode.Error
                      }
                    }
          } yield code
        }
    }

  private def unsupported(error: Throwable): Throwable = IllegalStateException(error.getMessage)

  private def handlers(
      api: HorizonApi[IO],
      client: HorizonLanguageClient[IO],
      ready: Deferred[IO, Navigator],
      exited: Deferred[IO, ExitCode],
      shutDown: Ref[IO, Boolean]
  ): HorizonLanguageServer[IO] =
    new HorizonLanguageServer[IO] {

      private def nav[A](use: Navigator => IO[A]): IO[A] = ready.get.flatMap(use)

      private def show(kind: MessageType, message: String): IO[Unit] =
        client.windowShowMessage(ShowMessageParams(kind, message))

      def initializeOp(params: InitializeParams): IO[InitializeOpOutput] =
        for {
          repos     <- workspaceRoots(params).traverse(WorkspaceRepo.discover).map(_.flatten.distinct)
          navigator <- Navigator.instance(api, repos, show(MessageType.WARNING, _))
          _         <- ready.complete(navigator)
        } yield InitializeOpOutput(
          InitializeResult(
            capabilities = ServerCapabilities(
              textDocumentSync = Some(TextDocumentSyncUnion.case1(TextDocumentSyncKind.FULL)),
              hoverProvider = Some(BooleanOrHoverOptions.case0(true)),
              definitionProvider = Some(BooleanOrDefinitionOptions.case0(true)),
              implementationProvider = Some(BooleanOrImplementationOptions.case0(true)),
              referencesProvider = Some(BooleanOrReferenceOptions.case0(true)),
              workspaceSymbolProvider = Some(BooleanOrWorkspaceSymbolOptions.case0(true))
            ),
            serverInfo = Some(ServerInfo(name = "horizon"))
          )
        )

      def initialized(params: InitializedParams): IO[Unit] = IO.unit

      // Nothing to flush; `exit` ends the session.
      def shutdownOp(): IO[Unit] = shutDown.set(true)

      // LSP: exit with 0 after `shutdown`, 1 without.
      def exit(): IO[Unit] =
        shutDown.get
          .flatMap(clean => exited.complete(if clean then ExitCode.Success else ExitCode.Error))
          .void

      def textDocumentDidOpen(params: DidOpenTextDocumentParams): IO[Unit] =
        nav(_.opened(params.textDocument.uri, params.textDocument.text))

      // Full sync: the last change carries the whole text.
      def textDocumentDidChange(params: DidChangeTextDocumentParams): IO[Unit] =
        params.contentChanges.lastOption match {
          case Some(TextDocumentContentChangeEvent.Case1Case(whole)) =>
            nav(_.changed(params.textDocument.uri, whole.text))
          case _ => IO.unit
        }

      def textDocumentDidClose(params: DidCloseTextDocumentParams): IO[Unit] =
        nav(_.closed(params.textDocument.uri))

      def textDocumentDefinitionOp(params: DefinitionParams): IO[TextDocumentDefinitionOpOutput] =
        nav(_.definition(params.textDocument.uri, params.position.line, params.position.character))
          .map(found => TextDocumentDefinitionOpOutput(definitions(found)))

      def textDocumentImplementationOp(
          params: ImplementationParams
      ): IO[TextDocumentImplementationOpOutput] =
        nav(
          _.implementations(
            params.textDocument.uri,
            params.position.line,
            params.position.character
          )
        ).map(found => TextDocumentImplementationOpOutput(definitions(found)))

      def textDocumentReferencesOp(params: ReferenceParams): IO[TextDocumentReferencesOpOutput] =
        nav(_.references(params.textDocument.uri, params.position.line, params.position.character))
          .flatTap(drained =>
            show(
              MessageType.INFO,
              s"Horizon: showing the first ${HorizonApi.MaxLocations} references only."
            ).whenA(drained.truncated)
          )
          .map(drained => TextDocumentReferencesOpOutput(drained.locations.map(toLsp)))

      def nullableHover(params: HoverParams): IO[NullableHoverOutput] =
        nav(_.hover(params.textDocument.uri, params.position.line, params.position.character))
          .map(info => NullableHoverOutput(Nullable.fromOption(info.flatMap(hoverOf))))

      def workspaceSymbolOp(params: WorkspaceSymbolParams): IO[WorkspaceSymbolOpOutput] =
        nav(_.workspaceSymbols(params.query))
          .map(hits => WorkspaceSymbolOpOutput(ListOfSymbolUnion.case0(hits.map(symbolOf))))

      def readFile(uri: String): IO[ReadFileOutput] =
        nav(_.readFile(uri)).map(found =>
          ReadFileOutput(
            Nullable.fromOption(
              found.map(file => protocol.ReadFileResult(file.text, file.languageId))
            )
          )
        )
    }

  /** LSP's `$/cancelRequest { id }`: jsonrpclib cancels the fiber answering `id`. */
  private final case class CancelParams(id: CallId)

  private given Codec[CancelParams] =
    Codec.from(
      Decoder.instance(_.get[CallId]("id").map(CancelParams(_))),
      Encoder.instance(c => Json.obj("id" -> Encoder[CallId].apply(c.id)))
    )

  private val cancelRequest: CancelTemplate =
    CancelTemplate.make[CancelParams]("$/cancelRequest", _.id, CancelParams(_))

  /** An unreadable message is answered with a JSON-RPC error by the channel; it is also
    * logged, since an editor rarely shows that error to anyone.
    */
  private def logUnreadable
      : fs2.Pipe[IO, Either[ProtocolError, Message], Either[ProtocolError, Message]] =
    _.evalTap {
      case Left(error) =>
        Console[IO].errorln(s"horizon lsp: unreadable message from the client: $error")
      case Right(_) => IO.unit
    }

  private def workspaceRoots(params: InitializeParams): List[JPath] = {
    val folders = params.workspaceFolders.toList.flatten.map(_.uri)
    val root    = params.rootUri.toList
    (if folders.nonEmpty then folders else root).flatMap(Navigator.filePath)
  }

  private def definitions(found: List[RemoteLocation]): DefinitionOrListOfDefinitionLink =
    DefinitionOrListOfDefinitionLink.case0(Definition.case1(found.map(toLsp)))

  private def toLsp(location: RemoteLocation): Location =
    Location(
      location.uri.render,
      Range(
        Position(location.range.startLine, location.range.startCharacter),
        Position(location.range.endLine, location.range.endCharacter)
      )
    )

  private def hoverOf(info: HoverInfo): Option[Hover] = {
    val signature = info.signature.orElse(info.displayName).map(s => s"```\n$s\n```")
    val parts     = signature.toList ++ info.documentation.filter(_.trim.nonEmpty)
    Option.when(parts.nonEmpty)(
      Hover(
        MarkedStringOrMarkupContent.case0(
          MarkupContent(MarkupKind.MARKDOWN, parts.mkString("\n\n---\n\n"))
        )
      )
    )
  }

  private def symbolOf(hit: SymbolHit): SymbolInformation =
    SymbolInformation(
      name = hit.displayName.getOrElse(hit.location.path),
      kind = hit.kind.flatMap(ScipKinds.get).getOrElse(SymbolKind.VARIABLE),
      location = toLsp(hit.location),
      containerName = Some(hit.location.repo.render)
    )

  /** SCIP's `SymbolInformation.Kind` numbers → LSP's `SymbolKind`, for the kinds scip-java
    * emits; anything else shows as a variable.
    */
  private val ScipKinds: Map[Int, SymbolKind] = Map(
    7  -> SymbolKind.CLASS,
    8  -> SymbolKind.CONSTANT,
    9  -> SymbolKind.CONSTRUCTOR,
    11 -> SymbolKind.ENUM,
    12 -> SymbolKind.ENUM_MEMBER,
    15 -> SymbolKind.FIELD,
    17 -> SymbolKind.FUNCTION,
    21 -> SymbolKind.INTERFACE,
    26 -> SymbolKind.METHOD,
    29 -> SymbolKind.MODULE,
    30 -> SymbolKind.NAMESPACE,
    33 -> SymbolKind.OBJECT,
    35 -> SymbolKind.PACKAGE,
    41 -> SymbolKind.PROPERTY,
    49 -> SymbolKind.STRUCT,
    53 -> SymbolKind.INTERFACE,
    54 -> SymbolKind.CLASS,
    55 -> SymbolKind.CLASS,
    58 -> SymbolKind.TYPE_PARAMETER
  )
}
