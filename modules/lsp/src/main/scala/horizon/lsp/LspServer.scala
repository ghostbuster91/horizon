package horizon.lsp

import java.nio.file.Path as JPath

import scala.concurrent.duration.*

import _root_.lsp.*
import cats.effect.std.Console
import cats.effect.{Deferred, ExitCode, IO, Ref}
import cats.syntax.all.*
import io.circe.{Codec, Decoder, Encoder, Json}
import jsonrpclib.fs2.given
import jsonrpclib.fs2.{CancelTemplate, FS2Channel}
import jsonrpclib.smithy4sinterop.{ClientStub, ServerEndpoints}
import jsonrpclib.{CallId, ErrorPayload, InputMessage, Message, OutputMessage, ProtocolError}
import smithy4s.{Document, Nullable}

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
            progress  <- WorkProgress.instance(client)
            server     = handlers(api, client, progress, ready, exited, shutDown)
            endpoints <- IO.fromEither(ServerEndpoints(server).left.map(unsupported))
            code      <- channel.withEndpoints(endpoints).use { _ =>
                      val in = input
                        .through(jsonrpclib.fs2.lsp.decodeMessages[IO])
                        .through(logUnreadable)
                        // Apply document-sync and exit notifications synchronously in
                        // arrival order before subsequent messages enter `FS2Channel`,
                        // which otherwise supervises every notification concurrently
                        // (causing didChange/didClose reordering and an exit-vs-EOF race).
                        .evalFilter(handleOrderedNotifications(_, ready, exited, shutDown))
                        .through(channel.inputOrBounce)
                        .compile
                        .drain
                        .flatMap(_ => exited.tryGet.map(_.getOrElse(ExitCode.Error)))
                      val out = channel.output
                        .map(normalizeError)
                        .through(jsonrpclib.fs2.lsp.encodeMessages[IO])
                        .through(output)
                        .compile
                        .drain
                      // stdin closing without `exit` is the editor going away: an error
                      // exit, as for an `exit` without `shutdown`. When `exit` arrived
                      // right before EOF, `exited` is already completed above with the
                      // right code.
                      IO.race(IO.race(in, exited.get), out).map {
                        case Left(Left(code))  => code
                        case Left(Right(code)) => code
                        case Right(_)          => ExitCode.Error
                      }
                    }
          } yield code
        }
    }

  private def unsupported(error: Throwable): Throwable = IllegalStateException(error.getMessage)

  private def handlers(
      api: HorizonApi[IO],
      client: HorizonLanguageClient[IO],
      progress: WorkProgress,
      ready: Deferred[IO, Navigator],
      exited: Deferred[IO, ExitCode],
      shutDown: Ref[IO, Boolean]
  ): HorizonLanguageServer[IO] =
    new HorizonLanguageServer[IO] {

      private def nav[A](use: Navigator => IO[A]): IO[A] =
        shutDown.get.flatMap {
          case true  => IO.raiseError(LspError.InvalidRequest("server has been shut down"))
          case false =>
            ready.tryGet.flatMap {
              case None            => IO.raiseError(LspError.ServerNotInitialized)
              case Some(navigator) => use(navigator)
            }
        }

      /** [[nav]], reporting progress to the editor while Horizon is asked. */
      private def asking[A](what: String, token: Option[ProgressToken])(
          use: Navigator => IO[A]
      ): IO[A] =
        progress.around(what, token)(nav(use))

      private def show(kind: MessageType, message: String): IO[Unit] =
        client.windowShowMessage(ShowMessageParams(kind, message))

      def initializeOp(params: InitializeParams): IO[InitializeOpOutput] =
        shutDown.get.flatMap {
          case true  => IO.raiseError(LspError.InvalidRequest("server has been shut down"))
          case false =>
            ready.tryGet.flatMap {
              case Some(_) => IO.raiseError(LspError.InvalidRequest("server already initialized"))
              case None    =>
                for {
                  repos <-
                    workspaceRoots(params).traverse(WorkspaceRepo.discover).map(_.flatten.distinct)
                  navigator <- Navigator.instance(api, repos, show(MessageType.WARNING, _))
                  _         <- progress.enable(
                         params.capabilities.window.flatMap(_.workDoneProgress).getOrElse(false)
                       )
                  accepted <- ready.complete(navigator)
                  _        <- IO.raiseUnless(accepted)(
                         LspError.InvalidRequest("server already initialized")
                       )
                } yield InitializeOpOutput(
                  InitializeResult(
                    capabilities = ServerCapabilities(
                      textDocumentSync =
                        Some(TextDocumentSyncUnion.case1(TextDocumentSyncKind.FULL)),
                      hoverProvider = Some(BooleanOrHoverOptions.case0(true)),
                      definitionProvider = Some(BooleanOrDefinitionOptions.case0(true)),
                      implementationProvider = Some(BooleanOrImplementationOptions.case0(true)),
                      referencesProvider = Some(BooleanOrReferenceOptions.case0(true)),
                      workspaceSymbolProvider = Some(BooleanOrWorkspaceSymbolOptions.case0(true))
                    ),
                    serverInfo = Some(ServerInfo(name = "horizon"))
                  )
                )
            }
        }

      def initialized(params: InitializedParams): IO[Unit] = IO.unit

      // Nothing to flush; `exit` ends the session.
      def shutdownOp(): IO[Unit] =
        shutDown.getAndSet(true).flatMap {
          case true  => IO.raiseError(LspError.InvalidRequest("server already shut down"))
          case false => IO.unit
        }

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
        asking("finding the definition", params.workDoneToken)(
          _.definition(params.textDocument.uri, params.position.line, params.position.character)
        )
          .map(found => TextDocumentDefinitionOpOutput(definitions(found)))

      def textDocumentImplementationOp(
          params: ImplementationParams
      ): IO[TextDocumentImplementationOpOutput] =
        asking("finding implementations", params.workDoneToken)(
          _.implementations(
            params.textDocument.uri,
            params.position.line,
            params.position.character
          )
        ).map(found => TextDocumentImplementationOpOutput(definitions(found)))

      def textDocumentReferencesOp(params: ReferenceParams): IO[TextDocumentReferencesOpOutput] =
        asking("finding references", params.workDoneToken)(
          _.references(params.textDocument.uri, params.position.line, params.position.character)
        )
          .flatTap(drained =>
            show(
              MessageType.INFO,
              s"Horizon: showing the first ${HorizonApi.MaxLocations} references only."
            ).whenA(drained.truncated)
          )
          .map(drained => TextDocumentReferencesOpOutput(drained.locations.map(toLsp)))

      def nullableHover(params: HoverParams): IO[NullableHoverOutput] =
        asking("reading the symbol", params.workDoneToken)(
          _.hover(params.textDocument.uri, params.position.line, params.position.character)
        )
          .map(info => NullableHoverOutput(Nullable.fromOption(info.flatMap(hoverOf))))

      def workspaceSymbolOp(params: WorkspaceSymbolParams): IO[WorkspaceSymbolOpOutput] =
        asking("searching symbols", params.workDoneToken)(_.workspaceSymbols(params.query))
          .map(hits => WorkspaceSymbolOpOutput(ListOfSymbolUnion.case0(hits.map(symbolOf))))

      def readFile(uri: String): IO[ReadFileOutput] =
        asking("reading the file", None)(_.readFile(uri)).map(found =>
          ReadFileOutput(
            Nullable.fromOption(
              found.map(file => protocol.ReadFileResult(file.text, file.languageId))
            )
          )
        )

      def listFiles(uri: String): IO[ListFilesOutput] =
        asking("listing the directory", None)(_.listFiles(uri)).map(found =>
          ListFilesOutput(
            Nullable.fromOption(
              found.map(entries => ListFilesResult(entries.map(entryOf)))
            )
          )
        )

      def listAncestors(uri: String): IO[ListAncestorsOutput] =
        asking("listing the directories", None)(_.listAncestors(uri)).map(found =>
          ListAncestorsOutput(
            Nullable.fromOption(
              found.map(listings =>
                ListAncestorsResult(
                  listings.map(listing =>
                    protocol.DirectoryListing(listing.uri, listing.entries.map(entryOf))
                  )
                )
              )
            )
          )
        )

      def searchText(params: SearchTextParams): IO[SearchTextOutput] =
        asking("searching text", None)(
          _.searchText(
            TextSearchRequest(
              query = params.query,
              regex = params.regex.getOrElse(false),
              caseSensitive = params.caseSensitive.getOrElse(false),
              repository = params.repository,
              excludeRepository = params.excludeRepository,
              path = params.path,
              limit = params.limit
            )
          )
        ).adaptError(invalidParams)
          .map(found =>
            SearchTextOutput(
              SearchTextResult(
                matches = found.hits.map(hit => SearchTextMatch(toLsp(hit.location), hit.snippet)),
                truncated = found.truncated,
                fileCount = found.fileCount
              )
            )
          )

      def readFiles(params: ReadFilesParams): IO[ReadFilesOutput] =
        asking("reading files", None)(
          _.readFiles(params.files.map(f => FileRequest(f.repository, f.path, f.revision)))
        )
          .adaptError(invalidParams)
          .map(answers => ReadFilesOutput(ReadFilesResult(answers.map(fileOf))))

      def findFiles(params: FindFilesParams): IO[FindFilesOutput] =
        asking("finding files", None)(
          _.findFiles(
            FileSearchRequest(params.repository, params.query, params.revision, params.limit)
          )
        )
          .adaptError(invalidParams)
          .map(found =>
            FindFilesOutput(
              Nullable.fromOption(
                found.map(files =>
                  FindFilesResult(
                    files.commit,
                    files.files.map(file => FindFilesFile(file.uri, file.path)),
                    files.truncated
                  )
                )
              )
            )
          )
    }

  /** LSP's work-done progress for a request waiting on Horizon, which takes a second or two:
    * `begin` once it has taken longer than [[WorkProgress.Delay]], `end` when it is
    * answered. The token is the request's own `workDoneToken` when the editor gave one,
    * else one this creates (`window/workDoneProgress/create`), only for an editor whose
    * `window.workDoneProgress` capability says it takes them. The request never waits on
    * any of it: the progress runs beside it, and failing to report is not its failure.
    */
  private final class WorkProgress private (
      client: HorizonLanguageClient[IO],
      enabled: Ref[IO, Boolean],
      tokens: Ref[IO, Long]
  ) {

    def enable(supported: Boolean): IO[Unit] = enabled.set(supported)

    def around[A](what: String, requested: Option[ProgressToken])(work: IO[A]): IO[A] =
      enabled.get.flatMap { supported =>
        if !supported && requested.isEmpty then work
        else
          Ref.of[IO, Option[ProgressToken]](None).flatMap { begun =>
            val announce =
              IO.sleep(WorkProgress.Delay) *>
                requested.fold(created)(IO.pure).flatMap { token =>
                  // Recorded in the same uncancelable step, so `end` follows any `begin` sent.
                  (report(token, WorkProgress.begin(what)) *> begun.set(Some(token))).uncancelable
                }
            announce
              .handleErrorWith(e =>
                Console[IO].errorln(s"horizon lsp: cannot report progress: ${e.getMessage}")
              )
              .start
              .bracket(_ => work)(announcing =>
                announcing.cancel *>
                  begun.get.flatMap(
                    _.traverse_(report(_, WorkProgress.End)).handleError(_ => ())
                  )
              )
          }
      }

    private def created: IO[ProgressToken] =
      tokens
        .getAndUpdate(_ + 1)
        .map(n => ProgressToken.case1(s"horizon/$n"))
        .flatTap(token => client.createWorkDoneProgress(WorkDoneProgressCreateParams(token)))

    private def report(token: ProgressToken, value: Document): IO[Unit] =
      client.progress(ProgressParams(token, value))
  }

  private object WorkProgress {

    /** Shorter waits (a text Horizon already sent, an edited line) show nothing. */
    val Delay: FiniteDuration = 150.millis

    def instance(client: HorizonLanguageClient[IO]): IO[WorkProgress] =
      (Ref.of[IO, Boolean](false), Ref.of[IO, Long](1L)).mapN(new WorkProgress(client, _, _))

    def begin(what: String): Document =
      Document.obj(
        "kind"    -> Document.fromString("begin"),
        "title"   -> Document.fromString("Horizon"),
        "message" -> Document.fromString(what)
      )

    val End: Document = Document.obj("kind" -> Document.fromString("end"))
  }

  private val ServerNotInitializedPrefix = "LSP_NOT_INITIALIZED:"
  private val InvalidRequestPrefix       = "LSP_INVALID_REQUEST:"
  private val InvalidParamsPrefix        = "LSP_INVALID_PARAMS:"

  private object LspError {
    val ServerNotInitialized: RuntimeException =
      RuntimeException(s"$ServerNotInitializedPrefix server not initialized")
    def InvalidRequest(detail: String): RuntimeException =
      RuntimeException(s"$InvalidRequestPrefix $detail")
    def InvalidParams(detail: String): RuntimeException =
      RuntimeException(s"$InvalidParamsPrefix $detail")
  }

  private val invalidParams: PartialFunction[Throwable, Throwable] = {
    case horizon.lsp.InvalidParams(detail) => LspError.InvalidParams(detail)
  }

  /** Handles `exit` and document-sync notifications inline on the input stream so they run
    * strictly in wire order and never race stdin EOF or each other; returns `false` when
    * handled so `FS2Channel` does not run them a second time.
    */
  private def handleOrderedNotifications(
      entry: Either[ProtocolError, Message],
      ready: Deferred[IO, Navigator],
      exited: Deferred[IO, ExitCode],
      shutDown: Ref[IO, Boolean]
  ): IO[Boolean] = entry match {
    case Right(InputMessage.NotificationMessage("exit", _)) =>
      shutDown.get
        .flatMap(clean => exited.complete(if clean then ExitCode.Success else ExitCode.Error))
        .as(false)
    case Right(InputMessage.NotificationMessage("textDocument/didOpen", payload)) =>
      val c = payload.data.hcursor.downField("textDocument")
      (c.get[String]("uri"), c.get[String]("text")).tupled match {
        case Right((uri, text)) =>
          ready.tryGet.flatMap(_.traverse_(_.opened(uri, text))).as(false)
        case Left(err) =>
          Console[IO]
            .errorln(s"horizon lsp: ignoring malformed didOpen: ${err.getMessage}")
            .as(false)
      }
    case Right(InputMessage.NotificationMessage("textDocument/didChange", payload)) =>
      val c    = payload.data.hcursor
      val uri  = c.downField("textDocument").get[String]("uri")
      val text = c
        .downField("contentChanges")
        .as[List[Json]]
        .map(_.lastOption.flatMap(_.hcursor.get[String]("text").toOption))
      (uri, text).tupled match {
        case Right((u, Some(t))) =>
          ready.tryGet.flatMap(_.traverse_(_.changed(u, t))).as(false)
        case Right((_, None)) => IO.pure(false)
        case Left(err)        =>
          Console[IO]
            .errorln(s"horizon lsp: ignoring malformed didChange: ${err.getMessage}")
            .as(false)
      }
    case Right(InputMessage.NotificationMessage("textDocument/didClose", payload)) =>
      payload.data.hcursor.downField("textDocument").get[String]("uri") match {
        case Right(uri) =>
          ready.tryGet.flatMap(_.traverse_(_.closed(uri))).as(false)
        case Left(err) =>
          Console[IO]
            .errorln(s"horizon lsp: ignoring malformed didClose: ${err.getMessage}")
            .as(false)
      }
    case _ => IO.pure(true)
  }

  /** Translates jsonrpclib's catch-all `code = 0` error payloads into standard LSP /
    * JSON-RPC error codes (`-32002`, `-32600`, `-32602`, `-32603`).
    */
  private def normalizeError(message: Message): Message = message match {
    case OutputMessage.ErrorMessage(callId, ErrorPayload(0, detail, data)) =>
      val stripped = detail.stripPrefix("ServerInternalError: ")
      if stripped.startsWith(ServerNotInitializedPrefix) then
        OutputMessage.ErrorMessage(
          callId,
          ErrorPayload(-32002, stripped.stripPrefix(ServerNotInitializedPrefix).trim, data)
        )
      else if stripped.startsWith(InvalidRequestPrefix) then
        OutputMessage.ErrorMessage(
          callId,
          ErrorPayload(-32600, stripped.stripPrefix(InvalidRequestPrefix).trim, data)
        )
      else if stripped.startsWith(InvalidParamsPrefix) then
        OutputMessage.ErrorMessage(
          callId,
          ErrorPayload(-32602, stripped.stripPrefix(InvalidParamsPrefix).trim, data)
        )
      else OutputMessage.ErrorMessage(callId, ErrorPayload(-32603, stripped, data))
    case other => other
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

  private def entryOf(entry: DirectoryEntry): ListFilesEntry =
    ListFilesEntry(entry.uri, entry.name, entry.isDirectory)

  private def fileOf(answer: FileAnswer): ReadFilesFile =
    answer.outcome match {
      case Left(error) =>
        ReadFilesFile(repository = answer.repository, path = answer.path, error = Some(error))
      case Right(file) =>
        ReadFilesFile(
          repository = answer.repository,
          path = answer.path,
          uri = Some(file.uri),
          commit = Some(file.commit),
          text = Some(file.text),
          languageId = Some(file.languageId)
        )
    }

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
    * and scip-go emit; anything else shows as a variable.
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
    58 -> SymbolKind.TYPE_PARAMETER,
    61 -> SymbolKind.VARIABLE,
    // An interface's method, which scip-go writes for every method an interface declares.
    67 -> SymbolKind.METHOD
  )
}
