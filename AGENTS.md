# AGENTS.md

This file provides guidance to ai agents when working with code in this repository.

## What this is

Horizon: cross-repository code intelligence over SCIP indexes for a self-hosted GHE
instance. It ingests SCIP indexes produced in CI by `scip-java`, with each file's source
text filled in by `horizon upload` from the CI checkout (ADR 0014), and serves
go-to-definition / find-references / find-implementations / hover across repository
boundaries. The cross-repo join works because, after
aggregation, every SCIP symbol string is fully qualified with package coordinates
(`scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#bar().`) — a reference in
one repo and a definition in another are the same string.

**Read `docs/spec.md`, `docs/scip-notes.md`, and `docs/adr/README.md` before making design decisions.**
`scip-notes.md` records what the indexer *actually* emits, verified against its source —
several points contradict upstream SCIP docs, and each one changes the design. `spec.md`
is the architecture doc (data model, storage, ingest pipeline, auth, GraphQL API, known
risks); where the schema (`modules/db/src/main/resources/db/migration`) disagrees with
its sketch, the migration's comments say why. `docs/adr/` records accepted architectural
decisions and invariants — add a new ADR whenever introducing or changing a significant
architectural decision.

## Commands

```sh
nix develop          # sbt + JDK 21 + PostgreSQL 16 + Garage + openssl — required, see below
sbt test             # everything
sbt formatAll        # scalafmt + scalafix; run on modified files before committing
```

Single module / single suite / single test:

```sh
sbt "db/testOnly horizon.db.SchemaInvariantsSuite"
sbt "ingest/testOnly horizon.ingest.IngestWorkerSuite"
sbt "ingest/testOnly horizon.ingest.IngestWorkerSuite -- -t \"runOnce claims the job*\""
sbt "db/compile"
sbt "ingest/Test/compile"
```

Running it locally (Postgres + Garage via `compose.yaml`, or booted by hand from the
devShell; config is `HORIZON_*` env vars, listed in the README):

```sh
sbt "cli/run worker"   # runs migrations, provisions the S3 bucket — start it before the api
sbt "cli/run api"      # GraphQL on :8080 (/api/graphql, /graphiql, /api/persisted-queries), / (landing page), /admin, /view, /login, /callback, /healthz, /readyz, /webhooks/ghe
sbt "cli/run repo register --repo org/name"
sbt "cli/run token issue --name local --repo org/name --expires-in 1d"
sbt "cli/run upload --url http://localhost:8080 --index index.scip --repo org/name --commit $SHA --ref refs/heads/main --ghe-token $GHE_TOKEN --wait"
```

The browser extension: `sbt browserExtension/packageExtension` lays it out unpacked under
`target/out/sjs1/scala-3.9.0/horizon-browser-extension/extension/` (load it with Chrome's
"Load unpacked" or Firefox's `about:debugging`) and zips it next to it. `nix build .#browser-extension`
(`nix/browser-extension.nix`) runs that task offline against `scala.lock.json` and exposes
the unpacked directory (`out`) and archive (`zip`); `nix build .#firefox-extension` wraps
the archive as an unsigned `.xpi` under Mozilla's extension directory layout. sbt 2's cache does
not key the link on `scalaJSLinkerConfig`, so after changing that, relink with a fresh
`Global / localCacheDirectory`.

The Neovim plugin (`editors/nvim`) is Lua, outside sbt, so `sbt test` does not run its
tests: `editors/nvim/test/run.sh` does, each `*_test.lua` in a clean headless Neovim against
a fake Horizon server (`test/harness.lua`). Nothing runs them automatically; run them after
touching the plugin. The devShell names its pinned Neovim by `HORIZON_TEST_NVIM` and keeps it
off `PATH`, so the `nvim` you edit with is still your own inside the shell.

To run the binary outside sbt, `sbt cli/stage` (sbt-native-packager) gives
`target/out/jvm/scala-3.9.0/horizon-cli/universal/stage/bin/horizon`. The `Dockerfile`
(`podman build -t horizon .`) copies that stage's `lib/` onto distroless's Java 21 image
(Temurin's whole JRE, no shell): the launcher's classpath is lifted into a java `@argfile`. The JRE is
not jlinked, because a module reached only by name (a TLS provider, `java.instrument`) is
invisible to `jdeps` and failed only at runtime, in the image. The runtime image is
distroless's `java21-debian12`, whose JRE may trail `JDK_IMAGE` by a patch release. `cli` excludes
`munit_3`, which twiddles-core (via Skunk) leaks into the compile scope.

`nix build .#cli` (or `nix build github:ghostbuster91/horizon#cli`) builds the same
binary as `result/bin/horizon` via scala-cli-nix (`derivation.nix`): real sbt runs offline
in the sandbox against `scala.lock.json`, which pins every artifact by hash. **Rerun
`scn lock-sbt` (on the devShell's PATH) after changing dependencies, plugins, modules or the
set of source files** — an artifact missing from the lock fails the build, it is never
fetched. The lock also scans `Compile / smithy4sAllExternalDependencies` and
`scalaJSLinkerModules` (recorded in the lockfile as `scanKeys`), what smithy4s codegen and
the Scala.js linker resolve themselves at task time. The sandbox has the dependencies of
`cli`'s `dependsOn` closure plus `derivation.nix`'s `extraModules` (`adminPanel`, which
the api links into its jar through a task, ADR 0041); a module the build reaches any
other way than `dependsOn` has to be added there.
Locking the Scala.js modules needs an `scn` that names a cross-versioned dependency with its
sbt 2 platform (`scalajs-dom_sjs1_3`, not `scalajs-dom_3`); an older one fails resolving it.
`derivation.nix` names `modules/{lsp,mcp}/src/main/smithy` in `extraSourceDirs`: the
lockfile lists only `.scala` sources, and Smithy4s codegen reads those directories — a new
codegen input directory has to be added there.

That launcher starts the JVM with a class-data-sharing archive that the build dumps from
offline `lsp`/`mcp` training sessions (`nix/cds-archive.sh`, ADR 0034). This halves
editor and agent startup. A failing training run fails `nix build`, so check it when
changing how those commands start up. The launcher also sends the JVM's own log to
stderr, since stdout is the protocol of `lsp` and `mcp`.

Module names (for `sbt "<module>/..."`): `scip`, `scipIndex`, `db`, `occurrenceBlob`,
`objectStore`, `telemetry`, `ingest`, `resolution`, `auth`, `apiQueriesJVM`, `apiQueriesJS`, `apiClient`, `api`, `lsp`, `mcp`, `cli`, `browserExtension`, `adminPanel`, `codeViewer` (see `build.sbt`'s
`lazy val` names, not the `name :=` artifact strings).

**The devShell is not optional.** `modules/db`'s schema tests boot a throwaway Postgres
cluster with `initdb`/`pg_ctl` (and a second, TLS-only one with `openssl`-made certificates,
ADR 0016), and `modules/object-store`'s tests boot a throwaway
Garage — both fail loudly rather than skip when the binary is absent, because the schema
and the object-store wire behavior (presigned-URL signing, non-AWS server quirks) are the
things under test, not something a mock could stand in for. If sbt was already running
when the flake changed, restart it — the running server keeps the `PATH` it started with.

`modules/db` and `modules/object-store` (and anything depending on them, e.g.
`ingest`) set `Test / fork := true` so the forked JVM's shutdown hook actually runs and
stops the cluster/server it booted; the long-lived sbt server JVM never exits on its own.

## Architecture

### Module graph (dependency order)

```
scip  →  scipIndex  →  occurrenceBlob
  ↓          ↓               ↓
  └──────────┴────→ ingest ←─┴── objectStore, db ←── resolution, auth
                       ↓                                      ↓
                      api ←───────────────────────────────────┘
                       ↓
   api-queries  →     cli   (the one binary: api | worker | indexer | upload | repo | token | session-key | login | lsp | mcp)
        ↓              ↑
   api-client → lsp, mcp ┘  (api-queries feeds api too; lsp and mcp depend on no server module)

   api-queries (Scala.js) → browser-extension  (no server module either; not part of cli)
                          → admin-panel        (linked into api's jar as a resource, ADR 0041)
                          → code-viewer        (likewise, ADR 0047)
```

- **`scip`** — the SCIP wire vocabulary: symbol string parsing, descriptors, package
  coordinates, the two hash keys (`symbol_hash`, `symbol_key`). Dependency-free on
  purpose: ingest, the API, and future tooling all share it without dragging in a
  database or protobuf runtime. `ScipSymbol.Global.isRepoScoped` (the `. .` sentinel, or
  scip-go's real name with version `.`, ADR 0044) is what decides whether a symbol's
  exact hash needs its repository: ask it, not `isSentinelPackage`, before hashing a
  symbol for a lookup by its string. A **local package** (`./<name>`,
  `PackageCoordinates.isLocal`, ADR 0053) is the sentinel with a name: `isSentinelPackage`
  is true of it, so every rule written for the sentinel holds for it, and it has a name
  only so that two modules of one repository are two packages. Recognise either through
  those two, never by comparing a name with `.`. The scheme is part of `symbol_key` (ADR 0048), so a
  schema's shape and the class generated for it are two keys, and the key is computed
  here and nowhere else, migrations included. `SymbolKeys.keyUnder` and
  `ScipSymbol.Global.under` are a symbol under another name of its package (ADR 0051),
  and `SymbolKeys.nameKey` is the scheme and descriptors alone (`symbol.name_key`): what
  lets SQL find that other name by a join, never a key to look a symbol up by.
- **`telemetry`** — what the `api`, `worker` and `indexer` roles log and trace with (ADR
  0032, 0040). `LogContext` is a fiber's log fields (an `IOLocal`, plus the current span's ids), and `Log` copies them
  into SLF4J's MDC for the one call that writes a line: never set the MDC any other way,
  since a fiber changes threads. `Telemetry` is otel4s's `Tracer` and `Meter`, no-op unless
  `HORIZON_OTEL_ENABLED=true`, and also handed to Skunk (`Sessions.pooled`), so statements
  are child spans. When enabled, `Telemetry.sdk` also registers `JvmMetrics` (over
  `java.lang.management`) and `IORuntimeMetrics` (`otel4s-instrumentation-metrics`), and
  the worker role registers `DbSizeMetrics` (`horizon.db.size` and `horizon.db.table.size`,
  with partitions rolled up). Log from `IO` through a `Log` on the role's `LogContext`, not a raw
  SLF4J logger, or the line carries no request or job.
- **`scip-index`** — streams an aggregated `index.scip` one `Document` at a time. Not one
  protobuf message: the aggregator concatenates a metadata-only `Index` with one `Index`
  per document (scip-notes §1), so a naive `Index.parseFrom(wholeFile)` would materialize
  the whole index at once. `ScipIndexReader.open` walks the top-level fields by hand with
  `CodedInputStream`; everything inside a document goes through generated classes.
  Document order is **nondeterministic** (parallel shard aggregation) — nothing may
  depend on it. Columns come out in UTF-16 code units whatever unit the index's
  `position_encoding` names (scip-go's are bytes of UTF-8; `Utf16Columns`, ADR 0044).
  `external_symbols` are read for their relationships only (`ExternalSymbols`, ADR 0045):
  what one says about a symbol is another repository's claim about it, and must not reach
  the `symbol` rows every repository shares. `ScipIndexMerge` is what `horizon upload`
  sends (ADR 0049): a job's indexes as one, each rebased onto the source root
  (`IndexPlacement`), a path two indexes of one tool name written as one document with
  the second's `local` symbols renumbered, and text filled in on the way (`ScipTextFill`
  is the same pass over one index). It refuses two tools, two languages or two texts for
  one path. With `allPackagesLocal` it also writes every package the indexes define as
  a local package (`LocalPackages`, ADR 0053; `PackageCoordinates.localName`, which gives
  the builds of one module one name): which packages is decided by
  definition occurrences alone, and every symbol of them is renamed wherever one is
  named (`Renaming`), `external_symbols` included. Anything new in an index that names
  a symbol has to be added to that walk.
- **`occurrence-blob`** — Horizon's own persisted formats (tier 2 below): a document's
  occurrences re-encoded against a per-document symbol dictionary, scodec, zstd-compressed;
  and `SourceText`, a document's text as a plain zstd frame, with the git blob sha and
  line count `document` records for it.
- **`object-store`** — occurrence blobs, source texts and raw uploaded indexes over any S3 API (AWS SDK
  v2). Tests run against a real **Garage** server, not a mock — MinIO was the original
  plan but nixpkgs marks it insecure/abandoned, hence `garage_2` in `flake.nix`.
- **`db`** — only the Flyway migrations (`src/main/resources/db/migration`) plus Skunk
  session plumbing. No query logic lives here; the schema is the thing under test. Two
  migrations are classes: `db.migration.V19__Symbol_key_with_scheme` (ADR 0048) re-keys
  every symbol through `SymbolKeys` (`SymbolRekey`), and `V23__Symbol_name_key` (ADR
  0051) adds and fills `symbol.name_key` (`SymbolNameKeys`), since a key is a digest SQL
  must not compute a second way. `MigrationStepsSuite` migrates to the version before a migration,
  writes rows, and migrates on.
  `Sessions` assembles sessions from Skunk's parts rather than `Session.Builder`, so that
  every connection's socket is a `ReplyDeadlineSocket` with tuned keepalive (ADR 0019).
  Do not go back to the builder or to Skunk's `readTimeout`: that timeout also fails idle
  pooled sessions.
- **`ingest`** — where everything meets: turns an aggregated index into a snapshot
  (`SnapshotIngest`/`SnapshotWriter`), and runs the job queue that gets it there
  (`IndexUploads`, `IngestJobs`, `IngestWorker`). Also what a release is and stays
  (ADR 0050): `HeadEnding` is the one `SET` clause for a snapshot that stops being its
  ref's head, `ReleaseTags` keeps a tag the release of one snapshot, and `ReleaseMarks`
  is `markRelease`. And a snapshot's package aliases (ADR 0051): the ones its upload
  stated, the ones `ParsedDocument.inferredAliases` reads off a document that defines
  one thing under two package names, and a repository's copies (`package_copy`).
- **`resolution`** — spec §2's "where is this defined?" algorithm
  (`DefinitionResolution`): local definition, then the sentinel stop, then exact
  `symbol_hash` and the same under a stated copy, then the approximate `symbol_key`
  fallback under every name of the symbol's package, ranked by `VersionOrder`, then the
  caller's ACL predicate. Pure logic over `db`'s existing schema — no migration
  of its own. Its caller is `api`, which also does the "raw symbol text → `SymbolId`"
  step (one hash via `horizon.scip.SymbolKeys` plus a `symbol_hash` lookup).
  `ResolvableSnapshots` is which snapshots resolution reads, as SQL: a default branch's
  head and the releases, a head that carries one included (ADR 0050). Spell it through
  there, never as `kind = 'release'`. `SymbolNames` is a symbol's names (ADR 0051): the
  keys of the same scheme and descriptors under the packages aliased to its own, read
  per query from the `symbol_twin` view (rows of one `name_key` whose packages
  `package_alias` pairs). A statement that follows names over and over joins that view
  itself, as the implementations walk does in its one recursive statement: never a loop
  of statements from the api. A package's aliases are asked for by its name in a
  `LATERAL` subquery (V25), for many symbols once for each package: joined on the name,
  `package_alias` is read whole for every row, and the `OFFSET 0` in its checks is what
  keeps their plans.
- **`auth`** — spec §5: GHE OAuth + PKCE with AES-GCM-encrypted server-side sessions
  (`LoginFlow`, `UserSessions`), Actions OIDC JWT validation against a cached JWKS
  (`GheActionsOidc`, `JwksSource`), Argon2id-hashed scoped upload tokens for non-Actions
  CI (`UploadTokens`), and sync repositories (`SyncRepositories`, ADR 0029): GHE asked as
  Horizon's own two GHE Apps (`SyncApps`, `GheAppConfig`, `GheAppJwt`), the sync App
  whether a token's repository may upload for its organization, the reader App what the
  repository it uploads for is. `GheOAuthConfig` keeps the OAuth host and the REST `apiBase`
  separate: GHE serves both off one host (`/api/v3`), github.com splits them. Also GHE's
  webhook deliveries (`GheWebhook`, ADR 0021). Every session lasts
  `UserSessions.Lifetime`, 24 hours (ADR 0022).
  The retained GHE token is sealed by `TokenCipher` (ADR 0024): data keys live wrapped in
  `session_cipher_key` and are unwrapped by a master (`KeyWrapping`: AWS KMS, or the
  environment key), `CipherKeys` is the keyring a running process reloads, and every
  sealed box names its key and is bound to a `SealContext`. Anything new that is sealed
  needs a context of its own; the KMS adapter is tested against a server speaking KMS's
  protocol (`KeyWrappingSuite`), since KMS cannot be run locally.
- **`api`** — Caliban GraphQL over http4s-ember. See "The API module" below.
- **`api-queries`** — `LspQueries`, `McpQueries`, `BrowserQueries`, `AdminQueries`: the GraphQL text of
  every query a client sends by hash. Dependency-free; `api` registers them as its persisted
  queries and a test checks each against the schema. Editing a query changes its hash, so
  a `horizon` older than the api has to be upgraded and is told so; that is accepted, and
  a query is edited in place, with no copy kept beside it (ADR 0053). Built for the JVM and
  for Scala.js (`shared/`, `jvm/`, `js/`): the text is shared, and only the JVM hashes
  (`PersistedQuery.hash`). The web clients take the api's hashes from
  `GET /api/persisted-queries` (`PersistedQueryRoutes`, over `Main.RegisteredQueries`,
  ADR 0042) and never compute one.
- **`lsp`** — `horizon lsp` (ADR 0010, 0012). A client of the GraphQL API only.
  `Navigator` holds the logic: the scope rule, `nearestSnapshot` over `HEAD`'s ancestry, and
  the buffer→snapshot translation through `api-client`'s `LineMap`. It is tested without the protocol. `LspServer`
  is the wire adapter, tested over Content-Length frames (`LspServerSuite`). The protocol is
  `horizon-lsp.smithy`: operations picked from lsp-smithy's LSP model into
  `HorizonLanguageServer` (served) and `HorizonLanguageClient` (stubbed, for
  `window/showMessage`), served by jsonrpclib. To answer a new request, add its `lsp#…`
  operation to the service. Where LSP allows a `null` result the model does not (it has no
  null), declare Horizon's own operation with a `@required @nullable` payload, as
  `NullableHover` does. stdout is the protocol, so nothing may print there. Horizon's own
  requests are `horizon/readFile` for a `HorizonUri` and `horizon/listFiles` for a
  `HorizonDirectory`, the same URI ending in a slash (the root's has no path); a file's
  never ends in one, so each parser refuses the other's. `horizon/listAncestors` takes
  either and lists every directory above it in one request (`Snapshot.trees`, one SQL
  statement), which is how an editor shows a file in its repository's tree; an editor
  must not walk down with one `horizon/listFiles` per directory. `horizon/searchText`,
  `horizon/readFiles` and `horizon/findFiles` are the `search_text`, `read_files` and
  `find_files` tools for an editor, answering with `horizon:` URIs; a request the editor
  got wrong is `InvalidParams` (`-32602`). Any
  request still waiting on Horizon after 150 ms reports LSP work-done progress
  (`LspServer.WorkProgress`), beside the request and never holding it up.
- **`api-client`** — what `lsp` and `mcp` share: `GraphQLClient` (persisted-query requests
  by hash, never by text), `Credentials` (the `hzs_` session `horizon login` stores), and
  the user's own checkout as both read it with JGit: `WorkspaceRepo` (`origin` → `RepoSlug`,
  `HEAD`'s first-parent ancestry) and `LineMap` (checkout file ↔ indexed file lines).
- **`mcp`** — `horizon mcp` (ADR 0011): the navigation as MCP tools for coding agents, over
  stdin/stdout. The MCP wire model (`mcp-spec.smithy`, `mcptraits.smithy`) is vendored from
  polyvariant/smithy4s-mcp; the tools are the operations of `horizon-tools.smithy`, whose
  doc comments are the descriptions the model reads — edit them as prompts. `McpServer`
  turns any `@mcpServerDefinition` service into tools (schemas via `JsonSchemas`; a failed
  call is an `isError` result, not a protocol error); `AgentTools` maps each onto
  `McpQueries` persisted queries and converts Horizon's 0-based, end-exclusive ranges to the
  tools' 1-based, inclusive ones. `Checkout` is the git repository `horizon mcp` started in:
  calls about it with no `revision` are answered from its newest indexed ancestor, with the
  lines of `at`/`symbols_at` translated through `LineMap`. A symbol is named by its string
  (`symbol`), with the repository it is asked about in (`in`, ADR 0053) when the string is
  one repository's own, or by a place it occurs (`at`). `horizon mcp <tool>` makes one call from
  the command line: `cli`'s `McpToolCommands` derives a decline subcommand per tool from the
  tool's input schema (`McpServer.tools`), so a new tool needs no CLI change. `lsp` and `mcp` share one jsonrpclib (0.2) and smithy4s
  (0.19) on the CLI classpath, so they move together.
- **`browser-extension`** — the Chrome/Firefox extension (ADR 0035) that makes GHE's file
  view navigable: hover card, Ctrl/Cmd-click to definition, references panel. Scala.js,
  linked to one classic script that the background, the content script and the options
  page each load (`Main`'s three exports). `GitHubPage` reads the commit and path off the
  code view's embedded payload, and `CodeView` hit-tests `#LC{n}` lines without ever
  writing to GHE's React DOM. The overlay is a closed shadow root of its own. Only the
  background (`HorizonClient`) holds the `hzs_` session and sends queries, and only
  `BrowserQueries` by name, for pages of the configured GHE origin, by the hashes each
  Horizon lists (`QueryHashes`, ADR 0042). Its tests run in Node.
- **`admin-panel`** — the page at `/admin` (ADR 0041) where an admin approves the
  libraries to index (ADR 0037). Scala.js, no UI framework: `Panel.update` is the whole
  behavior, a pure `(State, Action) → (State, List[Effect])` tested in Node; `View` draws a
  state into the DOM, and `Loop` runs effects as fibers that come back as actions on one
  queue. It sends `AdminQueries` by the hashes the api lists (ADR 0042), with the
  browser's session cookie, and nothing in
  the page guards anything: each field's resolver refuses non-admins. The api's
  `resourceGenerators` copies its `fullLinkJS` output and `src/main/resources` into the api
  jar under `horizon/admin/`, which `http/AdminRoutes` serves. So `api/compile` links it.
  A new admin task is a new tab: an admin-checked field, a query in `AdminQueries`, and an
  `Action`/`Effect` pair. Both lists draw a line per library, its builds together (ADR
  0052, `State.lines`, `approvalLines`), by the `baseArtifactId` the api sends: the panel
  never reads an artifact id itself, and its state and requests stay per artifact.
- **`code-viewer`** — Horizon's viewer at `/view/<owner>/<name>/<commit>/<path>` (ADR
  0047): a file as Horizon has it, for the locations no code host has a page for
  (generated sources, Maven artifacts' files). Built, linked into the api's jar (under
  `horizon/viewer/`, served by `http/ViewerRoutes`) and tested like `admin-panel`:
  `Viewer.update` is the whole behavior, `View` draws the file once and the selection on
  every render. It sends `BrowserQueries.Web*` with the session cookie; every link it
  draws is a location's `horizonUrl`, with its `hostUrl` beside.
- **`cli`** — `horizon.cli.Main`, a decline `CommandIOApp` dispatching to the role mains,
  the admin/upload commands and the editor/agent commands (`login`/`logout`/`lsp`/`mcp`,
  `EditorCommands`). `horizon upload` uploads the commit checked out in the source root
  (`CheckoutCommit`, ADR 0025), not `GITHUB_SHA`, which is only its fallback outside a git
  checkout. It takes `--index` once per indexer (`IndexArgument`, `<file>[=<directory>]`)
  and sends one merged index (`IndexFill.merged`, ADR 0049), with each one's tool, the
  package aliases the build's `*.aliases.txt` files and `--aliases` state
  (`PackageAliasFiles`, ADR 0051), and nothing if any index is refused.
  `--all-packages-local` says the repository publishes nothing (ADR 0053): the merge
  writes its packages as local ones, the CLI lists them with their local names, and
  leaves them out of the dependency list and the aliases it sends. It is refused for a release. `horizon indexed
  --packages` or `--release-version` asks `markRelease` instead of `isIndexed`
  (`ReleasePackages`, ADR 0050). In an Actions `pull_request` job it also refuses a checkout that is the job's
  merge commit, or that is not the head commit the event payload names: the server cannot
  check a pull request's commit, so this is the only place it is checked.
  `horizon indexer` is the artifact indexer role (ADR 0037), a client of the API only:
  `ArtifactIndexer` claims a job, `ArtifactSource` fetches the artifact with Coursier from
  exactly the repositories it was given, `ArtifactIndexBuilder` runs our scip-java fork's
  `index-artifact` on those jars, every input given so it resolves nothing (ADR 0043), and
  the index goes up under the claim. Before asking for work it expands new approvals
  (ADR 0052): `CrossBuild` reads an artifact id's base name, `ArtifactSource.artifactIds`
  asks the repositories for the group's artifacts of that name, and the builds found are
  reported to the api. `CrossBuild` lives in `scip`, which is why the api can read a base
  name too, for the admin's lists. Each job is one trace (`artifact.index`, a child span
  per stage), and its GraphQL requests carry a `traceparent` the API joins (ADR 0032).
  scip-java and a JDK are found at startup (`ArtifactIndexBuilder.locate`, which refuses a
  scip-java without `index-artifact`), not in the devShell: the suites stand in for both,
  and a real run needs a real scip-java.

### Storage model (Postgres + S3, no graph DB)

Every navigation query is a one-hop index lookup (`position → symbol`, `symbol →
definition`, `symbol → references`); the only recursive one is a type-hierarchy walk,
which a recursive CTE handles fine at real Java depths. Hence Postgres, not Neo4j.

Occurrences are split by access pattern because a large snapshot produces tens of
millions of individually-uninteresting rows:

- **Tier 1 — coarse postings, in Postgres** (`symbol_document`): one row per
  `(symbol, document)`, hash-partitioned by `repo_id` into 16 partitions so a snapshot's
  GC is a partition-local delete. Answers "which files/repos reference this symbol."
- **Tier 2 — precise ranges, in object storage**: each document's full occurrence list,
  re-encoded with a local symbol dictionary and zstd-compressed (`modules/occurrence-blob`).
  Fetched only when a file is opened. Definitions stay fully precise in Postgres (at most
  one per symbol, so it's cheap). A document with no occurrences has no blob.
- **Source texts, in object storage, once per repository and content** (ADR 0033):
  `repos/<repo_id>/sources/<git_blob_sha>/<uuid>.zst`, one `source_text` row each, named by every
  document with that text in any of the repository's snapshots. Not under a snapshot's
  prefix: `SnapshotGc` deletes one once no document names it and its grace period has
  passed. Ingest claims the row before writing the object, and both before the document,
  so anything new that stores or drops a text has to keep that order.
- **Cross-repo text search** (ADR 0039): `source_text_search` (`V15`) is a 1:1 sibling of
  `source_text` with a `pg_trgm` GIN index, populated only for `branch_head` snapshots (≤ 1
  MiB, NUL-free) and pruned by `SnapshotGc` when a text becomes release-only (unreferenced
  `source_text` rows cascade automatically). `TextSearch` uses Postgres + SQL ACLs +
  default-branch-head scope (ADR 0027) for candidate lookup (`RegexLiterals` extracts sound
  required literals for regexes; `SET LOCAL statement_timeout` bounds query latency), then
  fetches candidate S3 blobs in bounded chunks to verify exact/RE2J matches (`TextMatcher`)
  and extract line numbers and snippets. Exposed as GraphQL `Query.searchText` and MCP
  `search_text` (`McpQueries.SearchText`).

Two snapshot **kinds** drive two different retention profiles (`snapshot.kind`):
`branch_head` (aggressively GC'd) and `release` (kept while a head consumes a package it
would be read for — exact cross-repo resolution needs the *immutable* version a caller
actually compiled against). Both store the same data, definitions + postings + blobs
(ADR 0038), and both record `package_consumed_by` (ADR 0050): what keeps a release's
dependencies from being pinned by it, and from queueing up to be indexed themselves, is
that `droppable_release_snapshot` and `unprovided_package` count the consumers that are
heads (`head_consumption`, which also reads through copies and aliases, ADR 0051).

A commit has **one snapshot** (`UNIQUE (repo_id, commit_sha)`, ADR 0049), whatever
indexed it: `snapshot_tool` lists its tools, and nothing may key, scope or choose by one.
A branch head can also be a release (`snapshot.release_ref`, the tag, ADR 0050), so
`kind = 'release'` no longer finds every release. A release is kept one
`releaseGracePeriod` at a time (`snapshot.kept_until`): `SnapshotGc` gives a release its
first date, and when a date has passed either retires it or keeps it a period more.

Two keys per symbol serve two different directions and must not be conflated:
`symbol_hash` (exact, version included — definition resolution) vs. `symbol_key`
(scheme, package name and descriptors, version-stripped — reference aggregation, "who
calls this API across versions"). A package can have several names (ADR 0051): a
snapshot's `snapshot_package_alias` rows and a repository's `package_copy` rows say which,
the `package_alias` view says which are in force, and anything that adds up postings or
walks relationships by key takes a symbol's names (`SymbolNames`), not its one key.

### Ingest pipeline and the job queue

One binary (`cli`), two server roles: `api` (`horizon.api.Main`) and `worker`
(`horizon.ingest.Main`, which also runs the stale-job reaper and `SnapshotGc`). A third,
`indexer`, is a client of the api and feeds the same queue (ADR 0037). The flow:

1. CI calls `createIndexUpload` → gets a presigned PUT → uploads the raw `index.scip`
   directly to object storage → calls `finalizeIndexUpload`.
2. `IndexUploads.finalize` `stat`s the object and checks the size against what was
   declared at creation (the presigned URL's signature deliberately covers `host` alone,
   not content-length — see `docs/spec.md` §6 for why). Only then does it flip
   `index_upload.state` to `finalized` and insert the one `ingest_job` row it owns,
   idempotently (`ON CONFLICT (upload_id) DO NOTHING`, falls back to the existing job) —
   a CI retry must not create a second job.
3. A worker claims the oldest `queued` job with a single `SELECT … FOR UPDATE SKIP
   LOCKED` CTE + `UPDATE … RETURNING` (`IngestJobs.claim`) — one statement, so there's no
   window between reading and locking for a second worker to race into.
4. The worker (`IngestWorker`) streams the raw index straight out of object storage
   (`fs2.io.toInputStreamResource`, never materialized as bytes — peak memory must scale
   with the largest *document*, not the upload), and hands it to `SnapshotIngest.run`.
   Each document's text is in the index: `horizon upload` filled it in from the CI
   checkout (`ScipTextFill`, `CheckoutSources`), and appended every other file git tracks
   at the commit as a text-only document (`TrackedFiles`, read from git's objects, not
   the disk; ADR 0033). Ingest stores a text only if the repository doesn't already have
   it. Horizon never clones a repository (ADR 0014). The CLI also sends the indexed paths
   git does not track (`untrackedPaths`, `TrackedFiles.untracked`), generated sources
   mostly, which ingest records as `document.tracked = false` (ADR 0046): no code host
   has a page for them. Null is "not known", never "tracked".
5. `SnapshotIngest` writes one document per transaction (never one long transaction for
   the whole snapshot), then does the **atomic visibility flip**: every read filters
   `snapshot.status = 'ready'`, so ingest can write freely and flip status in one final
   tiny transaction, with no staging schema and no half-visible snapshot.
6. The job lands in `ready` (with the snapshot's id, from `IngestSummary`) or gets
   requeued to `queued` — a crashed worker must never leave a job stuck `running`
   forever, and `IngestJobs.markFailed` decides requeue-vs-permanently-failed from the
   attempt count the claim already incremented.

A build's resolved dependency list (ADR 0036) travels as `createIndexUpload`'s
`dependencies`, read by the CLI from scip-java's `*.dependency-scopes.txt` (sbt, with each
dependency's `DependencyScope`) or else `*dependencies.txt` files (`cli.DependencyLists`), staged in `index_upload_dependency` and recorded by ingest as
`snapshot_dependency`, which `packageDependents` (and the `find_dependents` tool) read from
each repository's default branch. It is not `package_consumed_by`, which is what the code
references, and "no list" (`has_dependency_list = false`) is unknown, never "depends on
nothing": anything new over dependencies keeps the two apart.

Idempotency is load-bearing throughout: same `(repo, commit_sha)` replaces cleanly (CI
retries, and two jobs that each upload one language, which is why every indexer of a
repository runs in the job that uploads, ADR 0049), same `upload_id` finalizes to the same
job. Two uploads do not replace (ADR 0026): a branch's, of a commit indexed from a
protected ref, and a pull request's, of a commit another ref indexed. The snapshot is
kept, and the job is `ready` without ingesting. A third takes only the head (ADR 0050): a
branch's, of a commit whose snapshot carries a release.

GraphQL sits in front of this as a thin control plane (`IngestResolver`); bulk bytes
never go through it.

A document that arrives without text (the CLI could not find the file, or refused one
resolving outside the repository; the upload bypassed the CLI) is a `missing_source_text`
`snapshot_warning`, not a failure. Nor is an occurrence range that describes no text
(ADR 0031): `ScipIndexReader` reads scalac's backwards span for a right-associative call
as the operator (scip-notes §6), and drops any other, which ingest records as a
`malformed_range` warning plus a `rejected_range` row per range. A range that does not
decode at all is still fatal. `IngestWorker.isPermanentFailure` decides which errors
skip retries — add deterministic failures there; it looks through causes, because the
index is read via `toInputStream`, which wraps a failing upload stream in an
`IOException("UpStream failed")`.

### The API module

Caliban is ZIO; everything else in the codebase is cats-effect `IO`. Rather than ZIO-ify
the pool/object store, the whole server runs as one `zio.Task`
(`zio-interop-cats` supplies `Async[Task]` for ember), and every resolver lifts its `IO`
call through `Bridge.task`, which runs it on a `Dispatcher[IO]` (`AppResources.dispatcher`).
**Never an `IORuntime` handed in from outside**: the dispatcher is acquired inside the
running `IO` (`Dispatcher.parallel`, last in `Main.resources`, so it is released — cancelling
whatever is still in flight — before the session pool). An `IOApp`'s own `runtime` is set only
by its `main`, so the CLI calling into `horizon.api.Main` would have read a null one. The
reverse crossing — `Main` running the server `Task` —
goes through `Bridge.toIO`, which must stay cancellable: SIGTERM is the IOApp cancelling
its main fiber, and an `IO.blocking` around `unsafe.run` made the process unkillable. Tests
cannot catch that one; check `/readyz` and SIGTERM against a real `cli/run api` when
touching startup.

`Bridge.task` takes a `Bridge.Runner` (`AppResources.runner`), not a bare dispatcher. It
also carries the request across: `RequestTelemetry`, outermost in `Main.serveHttp`, names
each request (`X-Request-Id`), opens its server span and keeps both as ZIO log annotations,
and `Bridge.task` restores them, as log fields and as the otel4s parent span, in the `IO` it
runs (ADR 0032). On the `Task` side, log through `Log.instance[Task]` over
`ZIO.logAnnotations`.

- **A `Location` says where it opens** (ADR 0047): `hostUrl` on its repository's code
  host, null for a file git does not track (ADR 0046) or a repository on no host (a Maven
  artifact), and `horizonUrl` in the viewer, always. Build one with `Links.location` from
  the document's `tracked`, never by hand; a client never builds a code host's URL.
- **Batching is mandatory**: a file view fans out `[Occurrence] → Symbol → definition`, so
  every per-symbol field resolves through a `DataSource` in `api/datasources` (one SQL
  query per batch), never a per-item query.
- **Who is asking** is `ViewerContext`, built per request in `http/ViewerLayer` (session
  cookie `horizon_session` or an `hzs_`-prefixed bearer → human; any other bearer → CI
  token/OIDC). `hzs_` bearers come from the device-flow login (`DeviceLoginRoutes`,
  `auth.DeviceFlow`). Its handle is GHE's device code sealed with the session cipher, so
  no pending-login state is stored. Ad-hoc queries are allowed
  only for authenticated humans (rate-limited by `AdHocRateLimiter`); everything else
  must be a persisted query, and CI may only call the ingest root fields. A bearer gets a
  job's progress and never `IngestJob.snapshot`, which leads to file contents (ADR 0020),
  and `isIndexed`'s yes or no about an upload it may make, authorized exactly as that
  upload (ADR 0030).
- **An Actions token covers one upload** (ADR 0025): the commit and ref its job ran for
  (`sha`, `ref`). A pull request's job (`event_name`) is held to its ref,
  `refs/pull/N/merge`, and to `branch_head`, with its commit taken on its word, since the
  token names only the merge commit. `OidcClaims.covers` is the rule; `IngestResolver`
  applies it at create and at finalize. Upload tokens and humans name their own commit and
  ref, and are not what this guards against: the concern is one CI job passing for another.
  Anything else an upload comes to declare about itself should be taken from the token
  when the token says it.
- **A token for another repository covers nothing, unless that repository is its
  organization's sync repository** (ADR 0029): Horizon's App installed on it for selected
  repositories, the job on its default branch, not a pull request's, and the upload's
  repository in the same organization by GHE's ids. `IngestResolver.delegated` takes the
  upload's visibility, id and default branch from GHE as the reader App, never from the
  token's claims, which describe the sync repository, and never from a `gheToken`; its
  commit and ref are the job's word, and it is never `from_protected_ref`.
- **A commit that is a branch's head and a tag's release stays both** (ADR 0050),
  whichever job comes last. A release's upload at a commit a branch indexed replaces the
  contents and keeps the branch's head (`SnapshotRowPlan`, `release_ref` the tag); a
  branch's upload at a commit whose snapshot carries a release takes the head and leaves
  the contents (`SnapshotPlacement.TookHead`, the job `ready` with
  `IngestSummary.TookHeadNote`). While a running job is still writing that release the
  branch's job waits for it (`SnapshotPlacement.Waits`, `IngestJobs.defer`: back in the
  queue, no attempt spent), so a job is never `ready` on a snapshot nobody can read yet. Anything that ends a head goes through `HeadEnding`,
  which asks whether it carries a release: such a head stays `ready`, as that release.
  `markRelease` sets the mark with no index (`IngestResolver.mark`): for the tag's job,
  authorized as the release's upload, and for the default branch's job, for its own head.
  Its `ref` has to be a tag, or a branch's job naming its own branch would pass for the
  first; no other branch may mark, since a mark makes a head one resolution reads.
- **Not every upload replaces its commit's snapshot** (ADR 0026). One from a protected ref
  (`from_protected_ref`, GHE's `ref_protected`, carried `createIndexUpload` →
  `index_upload` → `SnapshotRequest` → `snapshot`) is replaced only from a protected ref
  or a tag, and a pull request's upload replaces only its own pull request's.
  `SnapshotWriter.replaceSnapshot` answers `Kept` instead; the job then ends `ready` on
  the kept snapshot with `IngestSummary.KeptNote`. Anything new that deletes or hides a
  snapshot because of an upload has to ask the same two questions.
- **ACL filtering happens in SQL**, counts included (spec §5 "leak vector"), through
  `RepoAccess.visible(alias)` with the request's `RepoAccess` as a parameter (ADR 0013).
  `ViewerLayer` resolves it once per request: the viewer's private repo ids, from GHE's
  `/user/repos` cached per user in `auth.RepoGrants`, failing closed. Every new statement
  over repo data must use the fragment, and every `DataSource` request carries `access`.
- **A symbol named by its string is asked about in one snapshot or in none** (ADR 0053).
  `symbol(text, in)` names a repository and a revision: that snapshot is the symbol's
  `SymbolOrigin`, as a document is for a symbol reached by position, and a
  repository-scoped symbol is hashed with it. `symbol(text)` has none, and reads
  relationships from the snapshot its `definition` resolved to
  (`SymbolResolver.relationshipsQuery`), from every snapshot only when it resolves nowhere.
  Nothing detects two repositories stating the same coordinates: an upload says its
  packages are its own (`--all-packages-local`), and they arrive as local packages.
- **A symbol may be named only to a viewer who could read it off a file**: a `ready`
  snapshot they can read defines it, or references it (`SymbolVisibility`, used by
  `symbol(text)` and `searchSymbols`). The second is how a symbol of code Horizon has not
  indexed is reachable at all: the JDK's, a third-party library's. `searchSymbols` returns
  those only with `includeUndefined`, which `search_symbols` passes and the editor's
  shipped query does not. Ingest names such a symbol from its own string
  (`SymbolRow.fallbackName`), and that name must never replace one an index gave.
- **A Maven artifact is a `repo` row GHE knows nothing about** (ADR 0037):
  `maven:<group>/<artifact>`, `internal`, no GHE id, each version a `release` whose commit
  is the SHA-1 of the jar indexed (`ingest.MavenArtifact`). No GHE credential reaches one:
  `createIndexUpload` refuses the name and `finalizeIndexUpload` the upload. Which
  artifacts are indexed is an **admin's** word (`HORIZON_ADMIN_LOGINS`, the only thing in
  the API some signed-in people may do and others not): `ArtifactResolver`'s
  `unindexedArtifacts` shows `unprovided_package` across all repositories, and an approval
  is for the artifact, every version in use now and later, and for its other builds
  (ADR 0052: `cats-core_sjs1_3` with `cats-core_3`), which the indexer finds and
  `ArtifactIndexing.expand` approves, only inside the approved artifact's base name; an
  artifact's upload states its approved builds as package aliases. `ingest.ArtifactIndexing` is
  the queue: nobody files a job, `claim` makes the missing ones, and a claim is a lease
  held by an upload token of the `artifacts` scope. That token's upload gets its
  repository, ref and kind from the claim, never from the caller. Anything new a bearer
  may call goes in `GraphQLApi.CiAllowedRootFields` and checks its own token.
- **Across repositories, a repository's references are its default branch's** (ADR 0027).
  `GLOBAL` and `ORGANIZATION` count only the `ready` head of `refs/heads/<default_branch>`
  (`SymbolReferencesDataSource`'s `DefaultBranchHead`), because every branch and pull-request
  snapshot repeats most of `main`'s call sites; `REPOSITORY` and `DOCUMENT` read the snapshot
  asked in. A Maven artifact has no branch and is counted by the release indexed last
  (ADR 0038). Anything new that adds up postings across repositories takes the same one
  snapshot per repository. `repo.default_branch` is GHE's answer for an upload token or a
  human (`GheRepository.defaultBranch`); an Actions token has no claim for it, so an
  Actions upload's declared `defaultBranch` is recorded as it is. `repo register` sets it
  for a new row only.
- **A ref that stops uploading does not keep its last snapshot** (ADR 0028). Only a newer
  snapshot on the same ref supersedes one, so a `ready` `branch_head` is also retired
  (marked `superseded`, which `SnapshotGc` then drops) by GHE's webhook saying the pull
  request closed or the branch was deleted (`GheRefGone`, `ingest.RefRetirement`), and by
  `SnapshotGc` once it is `branchIdleRetention` old. Never the default branch's head or a
  `release`; never for idleness a `from_protected_ref` one. Anything new that keeps a
  snapshot `ready` without an upload on its ref has to say when it ends.
- **`repo.visibility` has two kinds of writer** (ADR 0018, 0021): an upload's handshake
  (`SnapshotWriter.upsertRepo`), which records GHE's answer either way, and GHE's webhook
  (`ingest.RepoVisibility`), which can only hide. Ingest must not write it
  (`resolveRepo`), and nothing else may make a repository more visible.
- **A `repo` row's identity is `ghe_repo_id`, GHE's own id, not `org/name`** (ADR 0023,
  `ingest.RepoIdentity`). Find a row for something GHE said by that id first; grant a
  private row with `GheGrants.covers`, never by comparing names; only an upload gives a
  row its id. A row without one (registered, or older than V8) is still known by name.
- Unhandled route errors are logged by `ErrorAction` in `Main.serve`; ember itself logs
  nothing through our SLF4J config.

## Conventions specific to this codebase

- **Enumerated schema columns are `text` + `CHECK`, never Postgres enum types** (a
  migration adding a value shouldn't need `ALTER TYPE`, which can't run in the same
  transaction as its use). Each corresponds to a Scala 3 enum in `horizon.db.SchemaVocabulary`
  with a `wireName` matching the SQL string exactly, decoded via `Codecs` with
  `text.eimap(X.fromWireName)(_.wireName)`. Adding a new status/kind means touching the
  migration's `CHECK`, the enum, and `Codecs` together.
- **Every surrogate id is its own opaque type** in `horizon.db.Ids`
  (`SnapshotId`, `DocumentId`, `UploadId`, `IngestJobId`, ...), declared `<: Long` or
  `<: UUID` rather than fully abstract — Skunk's `*:` codec composition is a match type
  that cannot reduce over a fully abstract type, so the bound is required, not stylistic.
  `RepoId` is the one exception: it lives in `horizon.scip` because it participates in
  the hash of sentinel-package symbols (spec §2/§7), so it's part of the symbol
  vocabulary rather than the schema.
- **`instance`, not `apply`**, for a class you construct once at startup; **`sql`** for a
  SQL-statements wrapper around a `Session`, constructed per use (e.g.
  `SnapshotWriter.sql(session)`); constructors are private so there's one way to build
  each. Statements are named `Query`/`Command` values next to their row-shape case
  classes, not inline strings, so a parameter/decoder mismatch is visible at the
  declaration site.
- **`F[_]` on traits, concrete `IO` on implementations** where there's genuinely one
  runtime (e.g. `SnapshotIngest`, `IngestWorker` are `IO`-only — there's one effect
  system and no prospect of a second); interfaces that need a test double
  (`ObjectStore[F[_]]`, `SourceTexts[F[_]]`) stay polymorphic.
- **Test doubles exist only where the real thing would need a bucket the test doesn't
  care about** (`InMemoryObjectStore`, and `ObservingObjectStore` to act partway through
  an ingest) — anything that is itself under test (the schema, S3 wire behavior,
  the job queue's SQL) runs against the real Postgres/Garage the devShell boots. Each
  mutating-state suite (job queue, uploads) gets its own throwaway database
  (`IngestHarness.create("some_name")`, underscores not hyphens — `CREATE DATABASE`
  doesn't quote the name) rather than sharing one across tests, specifically so "the
  queue starts empty" is a property of the code, not a race against test order.
- `-Wunused:all -Werror` is on; unused imports are left alone while iterating and
  cleaned up by `sbt formatAll` (scalafix `RemoveUnused`) right before committing.
