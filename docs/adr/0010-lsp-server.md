# 0010: An LSP server over the Horizon API (`horizon lsp`)

- **Status**: Accepted; the protocol library (Langoustine) is superseded by
  [0012](0012-lsp-on-lsp-smithy.md), and the device session's longer lifetime by
  [0022](0022-sessions-last-24-hours.md)

## Context

Horizon's only client today is GraphiQL. The navigation it serves (definition,
references, implementations, hover — spec §6's "position-keyed conveniences,
LSP-flavoured") is what an editor asks for, so the shortest path to everyday use is a
language server every LSP-capable editor can run, rather than a bespoke viewer.

Three things make this more than a protocol adapter:

1. **The editor's file is not the indexed file.** A checkout sits at some commit that
   may never have been indexed (only CI'd heads and releases are), and its buffers are
   edited. Positions must be translated between the buffer and the snapshot that was
   indexed, or answers point at the wrong token.
2. **Answers land outside the workspace.** A definition in `sbt/zinc@v2.1.0` is not a
   file on the user's disk.
3. **An editor is not a browser.** It has no session cookie, and spec §6 allows ad-hoc
   GraphQL only for authenticated humans, so it needs a human credential of its own.

## Decision

### Scope: cross-repo only in the workspace, everything in `horizon:` files

`horizon lsp` runs *alongside* the language's own server (Metals), and the editor
merges both servers' answers. To avoid duplicate answers, Horizon answers differently in
the two kinds of document:

- **Workspace files** (`file://`, inside the workspace's own repo): answers only what
  lies in *other* repos. That covers:
  - a `definition` that resolves outside the workspace repo;
  - `references` and `implementation` in other repos, filtered server-side so counts
    and paging stay correct;
  - `workspace/symbol` hits from other repos.

  Hover, and anything resolving inside the workspace repo, is left to Metals, which
  answers it from live compiler state rather than the last index. The one overlap left
  is a definition in a library: Metals opens the dependency's sources jar and Horizon
  opens the providing repo at the exact version, and both show.
- **`horizon:` documents** (files from other repos, see below): Metals knows nothing
  about them, so Horizon answers every request there — `definition`, `references`,
  `implementation`, `hover` — at full scope, its own repo included.

No completion, diagnostics or rename: the index cannot answer them.

### Module and library

A new `modules/lsp`, a client of the GraphQL API only — it does not depend on `api`,
`db` or `ingest`, so it cannot bypass the ACL by reading storage directly. Built on
**Langoustine** (cats-effect + fs2 JSON-RPC, typed LSP 3.17 definitions), started from
`horizon.cli.Main` as `horizon lsp` via `LangoustineApp.stream` over stdin/stdout. In
`lsp` mode all logging goes to stderr (or a file): stdout is the protocol.

### Which snapshot a workspace file belongs to

- The workspace folder's git repository is read locally with JGit: `origin`'s URL gives
  `org/name`; `HEAD` gives the commit.
- The LSP sends `HEAD`'s first-parent ancestry (bounded, e.g. 256 commits) to a new field
  `Repository.nearestSnapshot(commits: [String!]!): Snapshot`, which returns the first
  commit in the given order that has a ready snapshot the viewer can see. One round
  trip, no history on the server side, and re-asked when `HEAD` moves.
- No indexed ancestor → that workspace answers nothing (and says so once via
  `window/showMessage`), rather than guessing from another branch.

### Translating positions

For a document with an indexed counterpart, the LSP fetches `Document.text` at the
chosen snapshot and diffs it against the buffer (JGit `HistogramDiff`, line-based),
giving a line map from buffer to snapshot. A request in an unchanged line is translated
to the snapshot; a request inside an edited hunk gets no answer rather than a wrong one.
Translation runs one way only: every answer given for a workspace file lies in another
repo (see Scope), so no answer ever needs mapping back onto a local file.

### Files from other repos: the `horizon:` URI scheme

Locations outside the workspace are returned as
`horizon://<owner>/<name>@<commitSha>/<path>`. The client fetches content with a custom
request `horizon/readFile { uri } → { text, languageId }`. Requests made *inside* such a
document need no translation — it is the snapshot. Editors need a small shim to open
the scheme; the repo ships one for Neovim (`editors/nvim`: a `BufReadCmd` for
`horizon://*` that calls `horizon/readFile` and sets the buffer read-only). Other
editors get theirs when someone needs them.

### Authentication: OAuth device flow, proxied by Horizon

`horizon login --url <horizon>` runs GitHub's device authorization grant, with Horizon
as the party talking to GHE:

1. `POST /auth/device/start` → Horizon asks GHE for a device code with its own client
   id and returns `{ user_code, verification_uri, interval, expires_in, handle }`.
2. The user enters the code in the browser; the CLI polls `POST /auth/device/poll
   { handle }`. On success Horizon exchanges the device code for the GHE token, fetches
   `/user`, upserts the user, and creates an ordinary `user_session` row (longer TTL than
   a browser session, e.g. 30 days) — the GHE token stays sealed server-side exactly as
   for the browser login (ADR 0007).
3. The response is the session token, prefixed `hzs_`. The CLI stores it per Horizon URL
   in `$XDG_CONFIG_HOME/horizon/credentials` (mode 0600); `horizon lsp` sends it as
   `Authorization: Bearer hzs_…`.

`ViewerLayer` routes a bearer with the `hzs_` prefix to `UserSessions.authenticate`
(a human), every other bearer to the CI path as today. The editor never holds a GHE
credential and needs to know nothing but the Horizon URL. The OAuth app must have
**Enable Device Flow** ticked. `POST /logout` with the bearer revokes it.

### Queries are persisted

The LSP's GraphQL documents live in one shared place that both `api` (registers them
in `GraphQLRoutes`' persisted-query map at startup) and `lsp` (sends them by hash) read,
so an editor never spends the ad-hoc budget and a schema change that breaks a query
fails the build, not the editor. Every list is paged; `references` is drained up to a
cap (e.g. 2000 locations) and says so when truncated.

## Consequences

- Answers for heavily edited code degrade to "nothing", by design; freshness depends on
  CI indexing branch heads. Workspace-local navigation stays Metals' job, so this
  matters only for the cross-repo answers.
- `references`/`implementations` need a way to exclude one repository on the server
  (filtering pages client-side would break counts and paging).
- A second long-lived credential type for humans (device sessions) shares the session
  table, its revocation and its expiry; listing and revoking them from the CLI comes
  later.
- The `horizon:` scheme costs a per-editor shim; only Neovim's ships in v1.
- `api` gains the device-flow routes, `Repository.nearestSnapshot` and the persisted
  LSP queries; any change to those queries is now a compatibility surface for
  installed editors.

## Plan

1. **Server**: device-flow routes + `hzs_` bearer sessions; `nearestSnapshot`; an
   exclude-repository argument on `references`/`implementations`; shared persisted
   queries. Tests against the real Postgres as elsewhere.
2. **`modules/lsp`**: workspace → repo/snapshot resolution, the one-way position map,
   the requests (cross-repo-only for workspace files, full scope in `horizon:`
   documents), `horizon/readFile`.
3. **CLI + editor**: `horizon login`, `horizon lsp`, the Neovim shim, docs; end-to-end
   against the local stack with the sbt (99470e1) checkout jumping into zinc v2.1.0.

## Implementation notes

Decisions made while building it, within the scope above:

- **The device-flow handle is stateless.** It is GHE's device code plus its expiry,
  sealed with the session cipher (AES-GCM) and tagged so that no other sealed value is
  accepted as one. Nothing is stored between `start` and `poll`, and any api replica can
  answer a poll. Expired or foreign handles are refused without a call to GHE.
- **Release documents answer by definition.** A `release` snapshot keeps no occurrence
  blobs (spec §3), so in such a document nothing sat at any position, and an editor that
  jumped into `zinc@v2.1.0` could not ask for the references of what it landed on. In a
  document without a blob, position lookups (`hover`, `definition`, `references`,
  `implementations`) now match the position against that document's definitions in
  Postgres. Positions that are only references stay unanswerable there.
- **`implementations(excludeRepository:)`** drops an implementor only when no other
  repository declares its edge. The hierarchy walk still passes through the excluded
  repository.
- **`Document.implementations(line, character, …)`** was added next to
  `Document.references`, so the editor can make that request by position like the others.
- **jsonrpclib needs a payload.** It rejects any request or notification without
  `params`, which `shutdown` and `exit` never carry, so `LspServer` adds `{}` on the way in.
- **Text search and batch reads reach the editor too.** `horizon/searchText` and
  `horizon/readFiles` answer what the `search_text` and `read_files` tools do (ADR 0011,
  0039), through `LspQueries` of their own, so an editor does not start `horizon mcp` per
  call. Neither is position-keyed, so the scope rule does not apply: the editor chooses
  whether to leave out its own repository (`excludeRepository`). A file named with no
  revision in the workspace's repository is read at the newest indexed ancestor of `HEAD`,
  as the tools do.
- **So does finding a file by its path.** `horizon/findFiles` answers what the `find_files`
  tool does (`Snapshot.files`, `LspQueries.Files`): the files of one snapshot whose path
  contains a query, each with the `horizon:` URI that opens it. The snapshot is named as
  `horizon/readFiles` names one, the workspace's own repository at its indexed ancestor
  included, and a repository or snapshot Horizon lacks is `null`, as for
  `horizon/listFiles`. `Snapshot.files` does not say whether more matched than it
  returned, so `Navigator` asks for one more than the editor's limit and answers
  `truncated`; at the API's ceiling of 200 there is no one more to ask for, and a full
  list counts as cut short. The `find_files` tool answers `truncated` the same way.
- **A request waiting on Horizon shows progress.** A request takes a second or two, and
  nothing in the editor said so. After 150 ms, `LspServer` creates a work-done token
  (`window/workDoneProgress/create`, for an editor that declares `window.workDoneProgress`)
  or uses the request's own `workDoneToken`, and sends `$/progress` `begin`, then `end`
  when the request is answered or cancelled. The request does not wait for any of it.
  LSP answers `create` with `null`, which jsonrpclib cannot read as the model's empty
  result, so the operation is Horizon's own `CreateWorkDoneProgress`, like `NullableHover`.
