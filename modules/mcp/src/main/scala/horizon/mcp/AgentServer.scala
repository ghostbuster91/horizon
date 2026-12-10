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
      |interface elsewhere, reading another repository's tracked text files (sources, build
      |files, configs, docs, migrations, schemas) via read_file, list_files and find_files, or
      |searching file contents across repositories with search_text.
      |Code in your own working copy is better read from disk, since the index may be behind
      |it. In that repository, a call with no `revision` is answered from the newest indexed
      |ancestor of your HEAD, and lines you pass to symbols_at or as `at` are your files'
      |lines; list_snapshots shows which commit that is.
      |
      |Symbols are named by SCIP symbol strings, e.g.
      |`semanticdb maven maven/org.scala-sbt/zinc_2.13 2.1.0 sbt/internal/inc/Incremental#`.
      |Get one from search_symbols (by name) or symbols_at (off a line of a file), then pass
      |it, unchanged, to describe_symbol, find_references or find_implementations. A symbol
      |whose package name or version is `.` (the code of a repository that publishes no
      |package, a module indexed without a version) is one repository's own, and the same
      |string is another symbol in another repository: pass the repository it came from as
      |`in` with it, or name it by a place it occurs (`at`).
      |
      |Repositories are `owner/name`. Lines and columns are numbered from 1, ranges include
      |both ends. A location's `commit` is the indexed commit it belongs to: pass it as
      |`revision` to read_file to read the code around it.""".stripMargin

  /** The checkout containing the working directory, when there is one: the directory an
    * agent starts its MCP servers in is the project it works on.
    */
  private val checkout: IO[Option[Checkout[IO]]] =
    IO.blocking(Paths.get("").toAbsolutePath.normalize).flatMap(Checkout.discover)

  private def server(
      graphql: GraphQLClient[IO],
      version: String,
      checkout: Option[Checkout[IO]]
  ): IO[McpServerApi[IO]] =
    IO.fromEither(
      McpServer
        .instance(
          AgentTools.instance(graphql, checkout),
          ServerInfo("horizon", version, Some(Instructions))
        )(using HorizonTools)
        .left
        .map(IllegalStateException(_))
    )

  /** `horizon mcp`: the tools over MCP's stdio transport. stdout is the protocol, so the
    * note about which checkout it answers for goes to stderr: nobody reads a stdio server's
    * output, so this is how a person setting it up sees what it picked.
    */
  def run(graphql: GraphQLClient[IO], version: String): IO[Unit] =
    checkout.flatMap { local =>
      local.traverse_(c =>
        Console[IO].errorln(s"horizon mcp: answering for ${c.repository.render} from this checkout")
      ) *> server(graphql, version, local).flatMap(McpStdio.serve)
    }

  /** `horizon mcp <tool>`: one call, as an agent would make it, from the same checkout but
    * without the note: the caller sees the answer, and asked for nothing else.
    */
  def call(
      graphql: GraphQLClient[IO],
      version: String,
      tool: String,
      arguments: Document
  ): IO[CallToolResult] =
    checkout
      .flatMap(server(graphql, version, _))
      .flatMap(_.callTool(tool, Some(arguments), None, None))
}
