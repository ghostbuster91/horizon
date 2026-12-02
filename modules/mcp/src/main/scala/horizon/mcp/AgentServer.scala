package horizon.mcp

import java.nio.file.Paths

import cats.effect.IO
import cats.effect.std.Console
import cats.syntax.all.*
import mcptraits.McpServerApi
import modelcontextprotocol.CallToolResult
import smithy4s.Document

import horizon.client.GraphQLClient
import horizon.mcp.tools.HorizonTools

/** `horizon mcp` (ADR 0011): [[AgentTools]] served over MCP's stdio transport. */
object AgentServer {

  /** What every tool shares, for the model, once. */
  val Instructions: String =
    """Horizon is a code index across many repositories: the services, libraries and
      |dependencies of this organization, at the commits CI indexed. Use it for what lies
      |outside the repository you are working in: where a dependency's type is defined and
      |what it looks like, who calls an API in other repositories, which classes implement an
      |interface elsewhere. Code in your own working copy is better read from disk, since the
      |index may be behind it. In that repository, a call with no `revision` is answered from
      |the newest indexed ancestor of your HEAD, and lines you pass to symbols_at or as `at`
      |are your files' lines; list_snapshots shows which commit that is.
      |
      |Symbols are named by SCIP symbol strings, e.g.
      |`semanticdb maven maven/org.scala-sbt/zinc_2.13 2.1.0 sbt/internal/inc/Incremental#`.
      |Get one from search_symbols (by name) or symbols_at (off a line of a file), then pass
      |it, unchanged, to describe_symbol, find_references or find_implementations. Symbols of
      |a repository that publishes no package are named by a place they occur (`at`) instead.
      |
      |Repositories are `owner/name`. Lines and columns are numbered from 1, ranges include
      |both ends. A location's `commit` is the indexed commit it belongs to: pass it as
      |`revision` to read_file to read the code around it.""".stripMargin

  /** The tools as an MCP server, answering from the checkout containing the working
    * directory when there is one: the directory an agent starts its MCP servers in is the
    * project it works on. stdout may be the protocol, so the note about it goes to stderr.
    */
  def server(graphql: GraphQLClient[IO], version: String): IO[McpServerApi[IO]] =
    IO.blocking(Paths.get("").toAbsolutePath.normalize).flatMap(Checkout.discover).flatMap {
      checkout =>
        checkout.traverse_(local =>
          Console[IO]
            .errorln(s"horizon mcp: answering for ${local.repository.render} from this checkout")
        ) *>
          IO.fromEither(
            McpServer
              .instance(
                AgentTools.instance(graphql, checkout),
                ServerInfo("horizon", version, Some(Instructions))
              )(using HorizonTools)
              .left
              .map(IllegalStateException(_))
          )
    }

  /** `horizon mcp`: [[server]] over MCP's stdio transport. */
  def run(graphql: GraphQLClient[IO], version: String): IO[Unit] =
    server(graphql, version).flatMap(McpStdio.serve)

  /** `horizon mcp <tool>`: one call, as an agent would make it. */
  def call(
      graphql: GraphQLClient[IO],
      version: String,
      tool: String,
      arguments: Document
  ): IO[CallToolResult] =
    server(graphql, version).flatMap(_.callTool(tool, Some(arguments), None, None))
}
