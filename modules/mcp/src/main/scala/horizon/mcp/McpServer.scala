package horizon.mcp

import scala.collection.immutable.ListMap

import cats.effect.IO
import cats.effect.std.Console
import cats.syntax.all.*
import mcptraits.{McpServerApi, McpTool}
import modelcontextprotocol.*
import smithy.api.{Idempotent, Readonly}
import smithy4s.kinds.FunctorAlgebra
import smithy4s.{Document, Endpoint, Service}

/** Who the server says it is in `initialize`. `instructions` is MCP's server-level prompt:
  * what every tool shares, said once rather than in each tool's description.
  */
final case class ServerInfo(name: String, version: String, instructions: Option[String])

/** A smithy4s service marked `@mcpServerDefinition`, served as MCP tools: one tool per
  * operation, its schemas derived from the operation's input and output shapes
  * ([[JsonSchemas]]), its description from the operation's documentation.
  *
  * Built on polyvariant/smithy4s-mcp's `McpBuilder`, with what that prototype left open
  * settled the way the MCP specification asks:
  *   - a tool that fails, or is called with arguments that do not decode, answers with
  *     `isError: true` and the reason as text, so the model can correct itself; only an
  *     unknown tool name is a protocol error;
  *   - every result carries its structured content serialized as a text block too, since
  *     clients that predate `structuredContent` only show `content`;
  *   - the protocol version is negotiated rather than fixed.
  */
object McpServer {

  /** Newest first. The tool surface Horizon uses is the same in all of them; versions
    * before 2025-06-18 simply ignore `outputSchema` and `structuredContent`.
    */
  val SupportedProtocolVersions: List[String] =
    List("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")

  def negotiate(requested: String): String =
    if SupportedProtocolVersions.contains(requested) then requested
    else SupportedProtocolVersions.head

  /** Fails, naming the shape, when an operation's input or output has no JSON Schema here. */
  def instance[Alg[_[_, _, _, _, _]]](
      impl: FunctorAlgebra[Alg, IO],
      info: ServerInfo
  )(using service: Service[Alg]): Either[String, McpServerApi[IO]] =
    compile(impl).map { tools =>
      new McpServerApi[IO] {

        def initialize(
            protocolVersion: String,
            capabilities: ClientCapabilities,
            clientInfo: Implementation,
            _meta: Option[Map[String, Document]]
        ): IO[InitializeResult] =
          IO.pure(
            InitializeResult(
              protocolVersion = negotiate(protocolVersion),
              capabilities =
                ServerCapabilities(tools = Some(ToolsCapability(listChanged = Some(false)))),
              serverInfo = Implementation(name = info.name, version = info.version),
              instructions = info.instructions
            )
          )

        def listTools(
            cursor: Option[Cursor],
            _meta: Option[Map[String, Document]]
        ): IO[ListToolsResult] =
          IO.pure(ListToolsResult(tools = tools.values.map(_.tool).toList))

        def callTool(
            name: String,
            arguments: Option[Document],
            task: Option[TaskMetadata],
            _meta: Option[Map[String, Document]]
        ): IO[CallToolResult] =
          tools.get(name) match {
            case None       => IO.raiseError(UnknownTool(name))
            case Some(tool) => tool.call(arguments.getOrElse(Document.obj()))
          }

        def ping(): IO[Unit] = IO.unit
      }
    }

  final case class UnknownTool(name: String) extends RuntimeException(s"unknown tool: $name")

  private final case class CompiledTool(tool: Tool, call: Document => IO[CallToolResult])

  private def compile[Alg[_[_, _, _, _, _]]](impl: FunctorAlgebra[Alg, IO])(using
      service: Service[Alg]
  ): Either[String, ListMap[String, CompiledTool]] = {
    val run = service.toPolyFunction(impl)
    service.endpoints.toList
      .traverse(endpoint => compileTool(endpoint, run(_)))
      .map(_.map(tool => tool.tool.name -> tool).to(ListMap))
  }

  /** The tools a service serves, without an implementation: what a client lists. Fails as
    * [[instance]] does, naming the shape that has no JSON Schema here.
    */
  def tools[Alg[_[_, _, _, _, _]]](using service: Service[Alg]): Either[String, List[Tool]] =
    service.endpoints.toList.traverse(describeTool(_))

  private def describeTool[Op[_, _, _, _, _], I, E, O, SI, SO](
      endpoint: Endpoint[Op, I, E, O, SI, SO]
  ): Either[String, Tool] =
    for {
      hint   <- endpoint.hints.get[McpTool].toRight(s"${endpoint.id.show} is not an @mcpTool")
      input  <- JsonSchemas.toolSchema(endpoint.input)
      output <- JsonSchemas.toolSchema(endpoint.output)
    } yield {
      val readOnly = endpoint.hints.has[Readonly]
      Tool(
        name = hint.name.getOrElse(endpoint.id.name),
        inputSchema = input,
        outputSchema = Some(output),
        description = JsonSchemas.describe(endpoint.hints),
        annotations = Some(
          ToolAnnotations(
            readOnlyHint = Some(readOnly),
            destructiveHint = Option.when(readOnly)(false),
            idempotentHint = Some(readOnly || endpoint.hints.has[Idempotent])
          )
        )
      )
    }

  private def compileTool[Op[_, _, _, _, _], I, E, O, SI, SO](
      endpoint: Endpoint[Op, I, E, O, SI, SO],
      run: Op[I, E, O, SI, SO] => IO[O]
  ): Either[String, CompiledTool] =
    describeTool(endpoint).map { tool =>
      val name   = tool.name
      val decode = Document.Decoder.fromSchema(endpoint.input)
      val encode = Document.Encoder.fromSchema(endpoint.output)
      CompiledTool(
        tool,
        arguments =>
          decode.decode(arguments) match {
            case Left(error)  => IO.pure(failure(s"invalid arguments: ${error.getMessage}"))
            case Right(input) =>
              run(endpoint.wrap(input)).attempt.flatMap {
                case Right(out)  => IO.pure(success(encode.encode(out)))
                case Left(error) =>
                  val reason = Option(error.getMessage)
                    .filter(_.nonEmpty)
                    .getOrElse(error.getClass.getSimpleName)
                  Console[IO].errorln(s"horizon mcp: $name failed: $reason").as(failure(reason))
              }
          }
      )
    }

  private def text(value: String): ContentBlock = ContentBlock.text(TextContent(value))

  private def success(output: Document): CallToolResult =
    CallToolResult(
      content = List(text(smithy4s.json.Json.writeDocumentAsPrettyString(output))),
      structuredContent = Some(output)
    )

  private def failure(reason: String): CallToolResult =
    CallToolResult(content = List(text(reason)), isError = Some(true))
}
