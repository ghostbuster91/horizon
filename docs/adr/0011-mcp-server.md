# 0011: An MCP server for coding agents (`horizon mcp`)

- **Status**: Accepted
- **Date**: 2026-11-28

## Context

ADR 0010 brought Horizon's cross-repository navigation to editors. Coding agents need it
at least as much: an agent working in one repository cannot see how a dependency's API
is defined in another, or who calls an API it is about to change. It can only guess
from the sources jar, or not at all. The Model Context Protocol (MCP) is how agents take
tools, and every major agent speaks it over stdio.

An LSP is the wrong shape for an agent. An agent does not hold a cursor. It reads files,
searches for names, and asks questions about symbols. Positions are something it reads
off a numbered listing, not something it already has.

## Decision

### A tool surface keyed by symbol, not by position

`horizon mcp` serves eight read-only tools: `search_symbols`, `describe_symbol`,
`find_references`, `find_implementations`, `symbols_at`, `read_file`, `list_files`,
`list_repositories`. The agent's path is: find a symbol by name (`search_symbols`) or
read it off a line (`symbols_at`), then ask about the SCIP symbol string itself. The
string is globally meaningful after aggregation (spec §2), which is the property the
whole index rests on.

Lines and columns are **1-based with inclusive ends**, unlike Horizon's (and SCIP's)
0-based end-exclusive ranges. An agent's file reader numbers lines from 1, and a model
that has to convert will sometimes not. `read_file` returns `cat -n`-style numbered
lines for the same reason. The conversion happens in exactly one place (`AgentTools`).

A tool error the model can act on (an unknown repository, a missing revision, a
malformed argument) is a result with `isError: true` and a message saying what to do
instead, as the MCP specification asks. It is not a JSON-RPC error, which clients
surface as a failure rather than handing it to the model.

### Module and libraries

A new `modules/mcp`, a client of the GraphQL API only, like `lsp`. It depends on no
server module, so it cannot reach storage around the API's ACL. Every query is
persisted (`McpQueries` in `api-queries`, registered by the api next to `LspQueries`
and checked against the schema by the same test). An agent never spends the ad-hoc
budget, and a schema change that breaks a query fails the build. The persisted-query
transport and `Credentials` move from `lsp` into a shared `modules/api-client`.

The protocol layer starts from polyvariant/smithy4s-mcp, a work-in-progress prototype.
Its sources are vendored and fixed, not taken as a dependency: it is unpublished.

- The MCP wire model is Smithy (`mcp-spec.smithy`, vendored as is).
- `mcptraits.smithy` is trimmed to the server side: there is no elicitation, because
  Horizon asks the client nothing.
- The tools are the operations of `horizon-tools.smithy`. **Their doc comments are the
  descriptions the model reads**, so they are written for it, and editing them is
  prompt-tuning.
- `McpServer` serves any `@mcpServerDefinition` service. Each operation's input and
  output JSON Schemas are derived from its smithy4s schema, with descriptions and
  defaults. jsonrpclib dispatches the result.

What the prototype left open, and how it is settled:

- **Schema derivation fails at startup.** The prototype hit `???` at the first shape it
  could not describe (anything but `Int`/`String`). Now every primitive and every
  collection is covered. Unions and recursive shapes are refused with the shape named.
  `integer` is kept apart from `number`, and members keep their declared order.
- **Structured results are also sent as text.** Clients before 2025-06-18 show only
  `content`. The protocol version is negotiated, not fixed.
- **Cancellation works.** `notifications/cancelled` carries `{requestId}`, but the
  prototype decoded the whole params as a bare id, so no cancellation ever matched.
- **A bad line is answered, not fatal.** Blank lines are skipped, and an unparseable line
  gets a JSON-RPC parse error. The session continues.
- **Missing `params` need nothing.** The prototype patched in an empty object for
  messages without `params` (`ping`, `tools/list`). jsonrpclib 0.2 reads an omitted
  `params` as `{}` itself, as JSON-RPC 2.0 §4 allows.

The stack is jsonrpclib 0.2 on smithy4s 0.19, the same one `lsp` runs on since ADR 0012.
The two servers share the CLI's classpath, so they must move together.

### Authentication and scope

`horizon mcp` uses the session `horizon login` stores (ADR 0010), chosen exactly as
`horizon lsp` chooses it. The agent sees what its user sees. Unlike `lsp`, it does not
read the workspace's git state: an agent passes `revision` (or takes the default branch)
and, when it wants, `excludeRepository` for the repository it is working in.

## Consequences

- Agents get cross-repository answers through the same ACL'd, persisted, rate-free path
  as editors. `McpQueries` is a compatibility surface for installed clients, like
  `LspQueries`.
- **Known gap**: `describe_symbol`, `find_references` and `find_implementations` take a
  symbol string, which `symbol(text)` resolves for globally joinable symbols only. A
  sentinel-package symbol (a repository that publishes no package coordinates) is not
  meaningful without its snapshot (spec §2, §7). For those, `symbols_at` still gives
  each occurrence's definition, but references cannot be listed. Closing the gap means
  position-keyed variants of the three tools.
- `symbols_at` reads occurrence blobs, which `release` snapshots do not keep (spec §3).
  In a release document it finds nothing; the answer is to read the code and search.
- Smithy is now part of the build, in one module. Generated code is exempt from the
  compiler's warnings-as-errors.
