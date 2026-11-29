package horizon.mcp

import cats.effect.IO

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
      |index may be behind it.
      |
      |Symbols are named by SCIP symbol strings, e.g.
      |`semanticdb maven maven/org.scala-sbt/zinc_2.13 2.1.0 sbt/internal/inc/Incremental#`.
      |Get one from search_symbols (by name) or symbols_at (off a line of a file), then pass
      |it, unchanged, to describe_symbol, find_references or find_implementations.
      |
      |Repositories are `owner/name`. Lines and columns are numbered from 1, ranges include
      |both ends. A location's `commit` is the indexed commit it belongs to: pass it as
      |`revision` to read_file to read the code around it.""".stripMargin

  def run(graphql: GraphQLClient[IO], version: String): IO[Unit] =
    IO.fromEither(
      McpServer
        .instance(
          AgentTools.instance(graphql),
          ServerInfo("horizon", version, Some(Instructions))
        )(using HorizonTools)
        .left
        .map(IllegalStateException(_))
    ).flatMap(McpStdio.serve)
}
