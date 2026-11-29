package horizon.mcp

import cats.effect.IO
import io.circe.parser.parse
import io.circe.{Codec, Decoder, Encoder, Json}
import jsonrpclib.fs2.given
import jsonrpclib.fs2.{CancelTemplate, FS2Channel}
import jsonrpclib.smithy4sinterop.ServerEndpoints
import jsonrpclib.{CallId, Message, ProtocolError}
import mcptraits.McpServerApi

/** MCP's stdio transport: one JSON-RPC message per line, in both directions. stdout is the
  * protocol, so nothing else may write there; diagnostics go to stderr.
  */
object McpStdio {

  /** Serves `server` until the client closes stdin, which is how an MCP client ends a
    * stdio session.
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
            val in  = input.through(decode).through(channel.inputOrBounce).compile.drain
            val out = channel.output.through(encode).through(output).compile.drain
            IO.race(in, out).void
          }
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
      .through(fs2.text.lines)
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
