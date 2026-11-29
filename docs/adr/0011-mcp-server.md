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

Except where it is not: a symbol of a repository that publishes no package (`. .`, spec
§7) means something only next to the snapshot it occurs in, and those repositories are
most of the estate. So the three symbol tools also take the symbol by **position**
(`at`: repository, path, revision, line, column), exactly one of the two forms. The
position goes to `Document.symbol(line, character)`, which resolves it as `hover` and
`references` already do (snapshot-local first, the definition fallback in a release), so
references and implementations inside a leaf repository work for an agent as they do
for an editor. A bare `. .` symbol string is refused with a message naming `at`.

The tools do not hide how an answer was found:

- Every resolved definition carries `definitionPrecision`: `approximate` when spec §2's
  version fallback found it in a version other than the one the code was built against.
- `describe_symbol` lists `supertypes`, the symbols it implements or overrides one level
  up (`Symbol.relationships`, `isImplementation` edges), the reverse of
  `find_implementations`.
- `symbols_at` says `definitionsOnly` in a `release` snapshot (`Snapshot.kind`), whose
  `Document.occurrences` are its definitions alone, so an empty or short list there is
  not read as "this line uses nothing".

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
`horizon lsp` chooses it. The agent sees what its user sees.

### The agent's own checkout

An agent starts its MCP servers in the project it works on, so `horizon mcp` reads the
git checkout containing its working directory (`Checkout`), as `horizon lsp` reads its
workspace folders (ADR 0010): `origin` names the repository, `HEAD`'s first-parent
ancestry finds the newest indexed commit (`nearestSnapshot`). It only reads, through JGit.
`WorkspaceRepo`, `RemoteUrl` and `LineMap` move from `lsp` into `api-client` so that both
servers share them.

A call about that repository with **no `revision`** is answered from that commit. If none
of the last 256 is indexed, it is answered from the default branch. Lines the agent
passes (`at`, `symbols_at`) are its own files' lines, translated to the indexed file's by
`LineMap`, and `symbols_at` maps its answer back (`checkout: true`). A line changed since
the indexed commit has no answer, and the error names that commit, the same refusal the
editor gets rather than an answer about a different token. Locations stay numbered as
their own `commit` is, since they say which commit that is. A call that names a
`revision`, or another repository, is answered as asked. `list_snapshots` shows which
commit the checkout is answered from.

`excludeRepository` is still the agent's to pass: leaving out its own repository's
references is a choice, not a default.

### Finding files and commits

Two tools exist so an agent does not have to guess: `find_files` (`Snapshot.files`, a path
search over one snapshot's indexed documents) and `list_snapshots` (`Repository.snapshots`,
with `Snapshot.ref` and `kind`). Both read only indexed data. A file the indexer never
read (a build file, a resource) is unknown to `find_files`, `list_files` and `read_file`
alike.

## Consequences

- Agents get cross-repository answers through the same ACL'd, persisted, rate-free path
  as editors. `McpQueries` is a compatibility surface for installed clients, like
  `LspQueries`.
- Sentinel-package symbols are reachable only by position, never by string: an agent that
  found one with `search_symbols` passes its definition's location as `at`.
- In a `release` document `symbols_at` lists definitions only, because the snapshot
  keeps no occurrence blob (spec §3). What a release's code references is found by
  reading it.
- Only the checkout in the working directory is translated. An agent working in several
  repositories at once gets line translation for one of them; for the others it passes
  the indexed commit's lines with a `revision`, as `list_snapshots` names them.
- `horizon mcp` started outside a checkout, or in one whose `origin` names no
  `owner/name`, behaves as before: every call is answered as asked.
- Smithy is now part of the build, in one module. Generated code is exempt from the
  compiler's warnings-as-errors.
