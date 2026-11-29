# Horizon

Cross-repository code intelligence for a self-hosted GitHub Enterprise instance.

GHE renders code as text. It has no idea that `ImmutableList#of()` in one repo is the
same entity as the definition in another. Horizon ingests [SCIP][scip] indexes produced
in CI by [scip-java][scip-java], keeps bare git mirrors for file contents, and serves
precise navigation — go-to-definition, find-references, find-implementations, hover —
**across repository boundaries**.

The trick is that after aggregation every SCIP symbol string is fully qualified with
its package coordinates:

```
scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#bar().
└ scheme  └ mgr └ package name            └ ver └ descriptors
```

A reference emitted in repo A and the definition emitted in repo B are *the same
string*. Cross-repo linking is therefore exact, not heuristic — and the indexers
themselves never do it, because `Index.external_symbols` is always empty. Horizon is
the join.

## Modules

| Module | What it is |
|---|---|
| `modules/scip` | The SCIP wire vocabulary: symbol parsing, descriptors, package coordinates, and `symbol_hash` / `symbol_key` ([spec §2](docs/spec.md#2-domain-model)) |
| `modules/scip-index` | Streaming reader for an aggregated `index.scip` — one document at a time, never the whole file *(notes §1, §6)* |
| `modules/db` | Flyway schema migrations (`V1`–`V5`), surrogate IDs, Skunk codecs, and session plumbing ([spec §3](docs/spec.md#3-storage)) |
| `modules/occurrence-blob` | Tier-2 persisted format for a document's occurrences — per-document symbol dictionary, delta-encoded ranges, zstd *(spec §3)* |
| `modules/git` | Bare git mirrors read with JGit with optional HTTP token auth (`GitCredentials`) *(spec §3, notes §4)* |
| `modules/object-store` | Occurrence blobs and raw uploads over S3 (tested against real Garage), including presigned PUTs and bucket lifecycle provisioning *(spec §3, §6)* |
| `modules/ingest` | Streaming snapshot ingest, Postgres `SKIP LOCKED` job queue, retry backoff, heartbeats, stale-job reaper, and `SnapshotGc` *(spec §4)* |
| `modules/resolution` | Definition resolution (local → sentinel stop → exact `symbol_hash` → approximate `symbol_key` ranked by `VersionOrder` → ACL predicate) *(spec §2)* |
| `modules/auth` | GHE OAuth + PKCE + AES-256-GCM sessions, GHE Actions OIDC JWKS verification, Argon2id scoped upload tokens, and per-user ACL checks *(spec §5)* |
| `modules/api-queries` | The GraphQL documents `horizon lsp` and `horizon mcp` send by hash, shared by the api (which registers and schema-checks them) and the clients *(ADR 0010, 0011)* |
| `modules/api-client` | The clients' side of the API: persisted-query requests and the stored `hzs_` session *(ADR 0010, 0011)* |
| `modules/api` | Caliban GraphQL API with ZQuery batching, depth/field/cost limits, persisted queries, per-user ad-hoc rate limiting, CORS, the editor device-flow login, and `/healthz` / `/readyz` probes *(spec §6)* |
| `modules/lsp` | The language server: cross-repository navigation over the GraphQL API, next to the language's own server; LSP model from lsp-smithy *(ADR 0010, 0012)* |
| `modules/mcp` | The MCP server: the same navigation as tools for coding agents, served from Smithy-defined tools *(ADR 0011)* |
| `modules/cli` | Unified CLI binary (`api`, `worker`, `upload`, `repo register`, `token issue\|list\|revoke`, `login`, `logout`, `lsp`, `mcp`) *(spec §4, §5, §6)* |

## Building & Testing

```sh
nix develop          # sbt + JDK 21 + PostgreSQL 16 + Garage
sbt test             # runs all unit, schema (Postgres 16), S3 (Garage v2), and e2e suites
sbt formatAll        # scalafmt + scalafix (run before committing)
```

The devShell is not optional: the schema suites boot a throwaway PostgreSQL 16 cluster
with `initdb`/`pg_ctl` and the object-store suite boots a throwaway Garage v2 server.

## CLI Usage

```sh
# Server roles (both run Flyway migrations at startup; worker also provisions the S3 bucket/lifecycle)
sbt "cli/run api"
sbt "cli/run worker"

# Bootstrap a non-Actions repository and issue a scoped upload token
sbt "cli/run repo register --repo acme/widgets --clone-url https://ghe.example.com/acme/widgets.git --visibility private"
sbt "cli/run token issue --name jenkins --repo acme/widgets --expires-in 90d"
sbt "cli/run token list"
sbt "cli/run token revoke --id 1"

# Upload an aggregated SCIP index from CI (uses Actions OIDC automatically or HORIZON_UPLOAD_TOKEN)
sbt "cli/run upload --url https://horizon.example.com --index index.scip --repo acme/widgets --clone-url https://ghe.example.com/acme/widgets.git --commit $SHA --ref refs/heads/main --wait"
```

For local Postgres + Garage infrastructure, see [compose.yaml](compose.yaml).

## In the editor

`horizon lsp` is a language server that runs *next to* the language's own (Metals, jdtls)
and adds what that one cannot see: other repositories ([ADR 0010](docs/adr/0010-lsp-server.md)).

- In your own checkout it answers only across repositories: go-to-definition into a
  dependency's repo at the exact version you use, and references/implementations
  *elsewhere* (your own repo is left to the language server). It finds the newest
  indexed commit `HEAD` descends from and translates positions past your local edits;
  an edited line gets no answer rather than a wrong one.
- Locations in other repos are `horizon://owner/name@sha/path` documents, read-only,
  where every request (definition, references, implementations, hover) is answered.
- No completion, diagnostics or rename: the index cannot answer them.

```sh
horizon login --url https://horizon.example.com   # GHE device flow; once per machine
horizon lsp                                       # what the editor runs
horizon logout --url https://horizon.example.com  # revokes the session
```

`login` stores an `hzs_…` session in `$XDG_CONFIG_HOME/horizon/credentials` (mode 0600);
the GHE token itself stays on the server. The GHE OAuth app needs **Enable Device Flow**
ticked. Neovim: see [editors/nvim](editors/nvim/README.md). Other editors need their own
small handler for the `horizon:` scheme (the custom `horizon/readFile` request).

## For coding agents

`horizon mcp` is an [MCP](https://modelcontextprotocol.io) server on stdin/stdout that
gives an agent (Claude Code, or any MCP client) the same cross-repository index as tools
([ADR 0011](docs/adr/0011-mcp-server.md)). It uses the session `horizon login` stores, the
same way `horizon lsp` does.

| Tool | What it answers |
| --- | --- |
| `search_symbols` | Symbols whose name contains a query, in every repository you can see |
| `describe_symbol` | A symbol's signature, documentation, package and definitions |
| `find_references` | Who references a symbol, per file and by location (optionally not in one repository) |
| `find_implementations` | Implementations and overrides, at any depth |
| `symbols_at` | The symbols on a line of an indexed file: how to go from code to a symbol |
| `read_file`, `list_files` | Files of other repositories at an indexed commit |
| `list_repositories` | What is indexed |

```sh
horizon login --url https://horizon.example.com
claude mcp add horizon -- horizon mcp             # Claude Code; other clients: run `horizon mcp`
```

Symbols are SCIP symbol strings, lines and columns are 1-based. The tools are defined in
[`horizon-tools.smithy`](modules/mcp/src/main/smithy/horizon-tools.smithy); their
documentation there is the description the model reads.

## Container image

One image serves both roles; the command picks one. Configuration is the `HORIZON_*`
environment variables below.

```sh
podman build -t horizon .                     # or docker build (uses BuildKit cache mounts)
podman build --build-arg HORIZON_VERSION=1.2.3 -t horizon:1.2.3 .

podman run -d --env-file horizon.env -p 8080:8080 \
  -v horizon-mirrors:/var/lib/horizon/mirrors horizon api
podman run -d --env-file horizon.env \
  -v horizon-mirrors:/var/lib/horizon/mirrors horizon worker
podman run --rm --env-file horizon.env horizon token issue --name ci --repo org/name
```

- **Persist `/var/lib/horizon/mirrors`** (the bare git mirrors, `HORIZON_GIT_MIRROR_ROOT`);
  both roles read it, so in a multi-host deployment it must be shared or each host
  re-clones. Losing it costs a re-clone, not data.
- Distroless base with a jlinked JVM (~200 MB, about half of it the app's jars): no
  shell, so `podman exec … sh` won't work, and JVM flags go in `JDK_JAVA_OPTIONS`
  (default `-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError`; the JVM echoes it as
  a `NOTE: Picked up …` line on startup).
- Runs as distroless's `nonroot`, uid/gid `65532`; a bind-mounted mirror directory must be
  writable by it (named volumes inherit the ownership from the image).
- A GHE behind a private CA needs its certificate in a truststore mounted into the
  container, plus `-Djavax.net.ssl.trustStore=…` in `JDK_JAVA_OPTIONS`.
- Probes: `GET /healthz` (liveness) and `GET /readyz` (Postgres reachable) on the api.
  The image has no `HEALTHCHECK`; leave that to the orchestrator.
- Both roles exit promptly on SIGTERM.
- Outside a container, `sbt cli/stage` produces a launcher with the same classpath at
  `target/out/jvm/scala-3.9.0/horizon-cli/universal/stage/bin/horizon`.

## Key Environment Variables

| Variable | Role | Default |
|---|---|---|
| `HORIZON_DB_HOST`, `HORIZON_DB_PORT`, `HORIZON_DB_NAME`, `HORIZON_DB_USER`, `HORIZON_DB_PASSWORD` | `api`, `worker`, admin | `localhost:5432` / `horizon` |
| `HORIZON_S3_BUCKET`, `HORIZON_S3_REGION`, `HORIZON_S3_ENDPOINT`, `HORIZON_S3_ACCESS_KEY_ID`, `HORIZON_S3_SECRET_ACCESS_KEY` | `api`, `worker` | region `garage`, path-style `true` |
| `HORIZON_GIT_MIRROR_ROOT`, `HORIZON_GIT_TOKEN`, `HORIZON_GIT_USERNAME` | `api`, `worker` | username `x-access-token` |
| `HORIZON_HTTP_PORT`, `HORIZON_CORS_ALLOWED_ORIGINS`, `HORIZON_INSECURE_COOKIES` | `api` | `8080`, empty (disabled), `false` |
| `HORIZON_ADHOC_RATE_LIMIT_PER_MINUTE`, `HORIZON_ADHOC_RATE_LIMIT_BURST` | `api` | `60`, `20` |
| `HORIZON_GHE_HOST`, `HORIZON_GHE_OAUTH_*`, `HORIZON_GHE_OIDC_*`, `HORIZON_SESSION_CIPHER_KEY` | `api` | required |
| `HORIZON_GHE_API_BASE` | `api` | `$HORIZON_GHE_HOST/api/v3`; set `https://api.github.com` for github.com |
| `HORIZON_WORKER_ID`, `HORIZON_WORKER_LEASE_TIMEOUT`, `HORIZON_WORKER_MAINTENANCE_INTERVAL` | `worker` | `15m`, `5m` |
| `HORIZON_GC_DEFAULT_BRANCH_RETAIN`, `HORIZON_GC_RELEASE_GRACE_PERIOD` | `worker` | `3`, `1h` |
| `HORIZON_LOG_LEVEL` | all | `INFO` |

## Documents

| | |
|---|---|
| [docs/spec.md](docs/spec.md) | The specification: architecture, data model, API, auth, ingest, risks |
| [docs/scip-notes.md](docs/scip-notes.md) | What `scip-java` *actually* emits, verified against its source |
| [docs/adr/README.md](docs/adr/README.md) | Architecture Decision Records (ADRs) |

[scip]: https://github.com/sourcegraph/scip
[scip-java]: https://github.com/sourcegraph/scip-java
