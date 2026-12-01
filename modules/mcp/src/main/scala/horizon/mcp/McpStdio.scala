package horizon.mcp

import cats.effect.std.Queue
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.parser.parse
import io.circe.{Codec, Decoder, Encoder, Json}
import jsonrpclib.fs2.given
import jsonrpclib.fs2.{CancelTemplate, FS2Channel}
import jsonrpclib.smithy4sinterop.ServerEndpoints
import jsonrpclib.{CallId, ErrorPayload, InputMessage, Message, OutputMessage, ProtocolError}
import mcptraits.McpServerApi

/** MCP's stdio transport: one JSON-RPC message per line, in both directions. stdout is the
  * protocol, so nothing else may write there; diagnostics go to stderr.
  */
object McpStdio {

  /** Upper bound on a single JSON-RPC line so an unterminated stream cannot exhaust heap. */
  val MaxLineChars: Int = 16 * 1024 * 1024

  private val InvalidParamsCode: Int = -32602
  private val InternalErrorCode: Int = -32603

  /** Serves `server` until the client closes stdin and all in-flight responses have been
    * flushed to stdout.
    */
  def serve(server: McpServerApi[IO]): IO[Unit] =
    serve(server, fs2.io.stdin[IO](4096), fs2.io.stdout[IO])

  def serve(
      server: McpServerApi[IO],
      input: fs2.Stream[IO, Byte],
      output: fs2.Pipe[IO, Byte, Nothing]
  ): IO[Unit] =
    IO.fromEither(ServerEndpoints(server).left.map(e => IllegalStateException(e.toString)))
      .flatMap { endpoints =>
        FS2Channel
          .resource[IO](cancelTemplate = Some(cancelled))
          .flatMap(_.withEndpoints(endpoints))
          .use { channel =>
            (Ref.of[IO, Pending](Pending.empty), Queue.unbounded[IO, Option[Message]]).flatMapN {
              (pending, outQueue) =>
                def closeOutIfDrained(state: Pending): (Pending, Boolean) =
                  if state.isDrained && !state.closedOut then (state.copy(closedOut = true), true)
                  else (state, false)

                val closeOut: Boolean => IO[Unit] =
                  done => outQueue.offer(None).whenA(done)

                def trackIncoming(entry: Either[ProtocolError, Message]): IO[Unit] = entry match {
                  case Left(_) =>
                    pending.update(s => s.copy(parseErrors = s.parseErrors + 1))
                  case Right(InputMessage.RequestMessage(_, callId, _)) =>
                    pending.update(s => s.copy(requests = s.requests + callId))
                  case Right(InputMessage.NotificationMessage(method, params))
                      if method == "notifications/cancelled" =>
                    Decoder[Cancelled].decodeJson(params.data) match {
                      case Right(c) =>
                        pending
                          .modify(s =>
                            closeOutIfDrained(s.copy(requests = s.requests - c.requestId))
                          )
                          .flatMap(closeOut)
                      case Left(_) => IO.unit
                    }
                  case Right(_) => IO.unit
                }

                def trackOutgoing(message: Message): IO[Unit] = message match {
                  case OutputMessage.ErrorMessage(CallId.NullId, _) =>
                    pending
                      .modify(s =>
                        closeOutIfDrained(s.copy(parseErrors = (s.parseErrors - 1).max(0)))
                      )
                      .flatMap(closeOut)
                  case om: OutputMessage =>
                    pending
                      .modify(s => closeOutIfDrained(s.copy(requests = s.requests - om.callId)))
                      .flatMap(closeOut)
                  case _ => IO.unit
                }

                val in =
                  input
                    .through(decode)
                    .evalTap(trackIncoming)
                    .through(channel.inputOrBounce)
                    .compile
                    .drain
                    .guarantee(
                      pending
                        .modify(s => closeOutIfDrained(s.copy(stdinClosed = true)))
                        .flatMap(closeOut)
                    )

                val pump =
                  channel.output
                    .map(normalizeError)
                    .evalMap(msg => outQueue.offer(Some(msg)) *> trackOutgoing(msg))
                    .compile
                    .drain

                val out =
                  fs2.Stream
                    .fromQueueNoneTerminated(outQueue)
                    .through(encode)
                    .through(output)
                    .compile
                    .drain

                // Keep `pump` alive while `out` drains everything queued before `None`.
                // `in` finishes at stdin EOF and signals `None` once all in-flight responses
                // have been enqueued into `outQueue`.
                pump.background.use { _ =>
                  in.background.use(_ => out)
                }
            }
          }
      }

  private final case class Pending(
      requests: Set[CallId],
      parseErrors: Int,
      stdinClosed: Boolean,
      closedOut: Boolean
  ) {
    def isDrained: Boolean = stdinClosed && requests.isEmpty && parseErrors == 0
  }

  private object Pending {
    val empty: Pending = Pending(Set.empty, 0, stdinClosed = false, closedOut = false)
  }

  /** Maps jsonrpclib's catch-all `code = 0` error payloads onto standard JSON-RPC / MCP
    * error codes (`-32602` for unknown tools, `-32603` for other internal errors).
    */
  private def normalizeError(message: Message): Message = message match {
    case OutputMessage.ErrorMessage(callId, ErrorPayload(0, detail, data)) =>
      val stripped = detail.stripPrefix("ServerInternalError: ")
      val code     =
        if stripped.startsWith("unknown tool:") then InvalidParamsCode else InternalErrorCode
      OutputMessage.ErrorMessage(callId, ErrorPayload(code, stripped, data))
    case other => other
  }

  /** MCP's `notifications/cancelled` names the request in `requestId`; jsonrpclib cancels
    * the fiber answering it, and no response is sent, as the specification asks.
    */
  private final case class Cancelled(requestId: CallId)

  private given Codec[Cancelled] =
    Codec.from(
      Decoder.instance(_.get[CallId]("requestId").map(Cancelled(_))),
      Encoder.instance(c => Json.obj("requestId" -> Encoder[CallId].apply(c.requestId)))
    )

  private val cancelled: CancelTemplate =
    CancelTemplate.make[Cancelled]("notifications/cancelled", _.requestId, Cancelled(_))

  /** Each non-blank line is one message. An unparseable one is answered with a parse
    * error, as JSON-RPC asks, instead of ending the session. A message without `params`
    * (`ping`, `tools/list`) needs nothing done: jsonrpclib reads it as `{}`.
    */
  val decode: fs2.Pipe[IO, Byte, Either[ProtocolError, Message]] =
    _.through(fs2.text.utf8.decode)
      .through(fs2.text.linesLimited(MaxLineChars))
      .filter(_.trim.nonEmpty)
      .map { line =>
        parse(line).left
          .map(e => ProtocolError.ParseError(e.getMessage))
          .flatMap(json =>
            Decoder[Message]
              .decodeJson(json)
              .left
              .map(e => ProtocolError.InvalidRequest(e.getMessage))
          )
      }

  val encode: fs2.Pipe[IO, Message, Byte] =
    _.map(message => Encoder[Message].apply(message).noSpaces + "\n").through(fs2.text.utf8.encode)
}
