# 0039: Cross-repository text search over `source_text` with Postgres `pg_trgm` and RE2J

- **Status**: Accepted

## Context

`search_symbols` and `find_references` answer semantic questions over SCIP symbols, but
many cross-repository lookups are textual rather than symbolic: Kafka topic names, HTTP
routes, environment variables, feature flags, config keys, SQL table names, build files,
and non-JVM files. ADR 0033 now uploads every tracked text file alongside SCIP-indexed
sources and stores each distinct file content once per repository in `source_text`.

Adding a dedicated external search service (such as Zoekt or an embedded Lucene cluster)
would introduce a new stateful operational component outside Postgres and S3, along with a
separate synchronization and ACL path. Horizon already runs PostgreSQL 16 with `pg_trgm`
enabled (`V1__initial_schema.sql`) and already splits symbol navigation into a coarse
Postgres tier plus an exact S3 tier (ADR 0001).

## Decision

1. **Two-tier Postgres + S3 text search (zero new infrastructure).**
   - **Tier 1 (Postgres candidate index):** Migration `V15__source_text_search.sql` adds a
     1:1 sibling table `source_text_search (source_text_id bigint PRIMARY KEY REFERENCES
     source_text ON DELETE CASCADE, content text NOT NULL)` indexed with
     `USING gin (content gin_trgm_ops)`.
   - Keeping searchable text in a sibling table rather than a column on `source_text` keeps
     `source_text` tuples small and HOT-updatable when `claimSourceText` bumps
     `last_used_at`, avoids GIN bloat for `release`-only texts, and lets `SnapshotGc`'s
     deletion of unreferenced `source_text` rows cascade automatically.
   - **Tier 2 (S3 verification and snippet extraction):** Postgres narrows candidates and
     enforces SQL ACLs (`RepoAccess.visible`, ADR 0013), default-branch-head scope, and
     path/repository filters. The API fetches only the top-K candidate blobs from S3
     (`source_uri`) in bounded parallel chunks, verifies exact literal or RE2 regex
     matches, caps hits per file (`MaxMatchesPerFile = 10`), and extracts line numbers,
     columns, and bounded line snippets — stopping as soon as `limit` matches are found.

2. **Scope: each visible repository's default branch head only (ADR 0027).**
   - `searchText` joins `snapshot` with `s.status = 'ready' AND s.kind = 'branch_head' AND
     s.ref = 'refs/heads/' || r.default_branch`, matching `SymbolReferencesDataSource`'s
     cross-repository rule so feature branches, open pull requests, and historical releases
     do not duplicate matches.
   - Results are deduplicated per `(repo_id, relative_path)` via `DISTINCT ON` (newest
     `indexed_at` / `id` first), so a repository whose default branch is indexed by more
     than one SCIP tool returns each file once.

3. **Ingest and GC.**
   - `SnapshotIngest` populates `source_text_search` only for `branch_head` snapshots (not
     `release`), only when the claimed `source_text` row is not already indexed
     (`claim.searchIndexed`), and skips empty texts, texts larger than
     `SnapshotIngest.MaxSearchTextBytes` (1 MiB, matching `TrackedFiles.MaxFileBytes`), or
     texts containing NUL bytes (`\u0000`, which Postgres `text` rejects).
   - Unchanged files across consecutive uploads are neither re-uploaded to S3 nor
     re-indexed in `source_text_search`. Existing `source_text` rows from before V15 (or
     first created by a `release` snapshot) are backfilled automatically on the next
     `branch_head` upload without re-uploading their S3 object.
   - `SnapshotGc` cascades `source_text_search` deletions when unreferenced `source_text`
     rows are swept, and additionally prunes `source_text_search` rows whose `source_text`
     is kept alive only by `release` snapshots once past `sourceTextGracePeriod`.

4. **Linear-time RE2 regexes and sound trigram extraction.**
   - Regex matching on the API uses `com.google.re2j:re2j` (pure JVM linear-time NFA,
     immune to catastrophic backtracking / ReDoS), with `MULTILINE` enabled and caps on
     pattern length (`MaxRegexLength = 500`) and compiled program size
     (`MaxRegexProgramSize = 1000`).
   - Postgres never evaluates raw user regexes (avoiding POSIX-vs-RE2 syntax mismatches such
     as `\b` being backspace in Postgres ARE). Instead, `RegexLiterals.extract` extracts a
     sound over-approximation of required literal substrings (`AND`/`OR` of trigram-bearing
     `ILIKE` predicates) for Postgres candidate filtering, and RE2J verifies the exact
     pattern against the fetched S3 text.
   - Global searches without a `repository` filter must include at least one
     trigram-indexable literal; searches restricted to a single `repository` may omit one
     (e.g. `v[0-9]+`). Every Postgres candidate query runs inside a transaction with
     `SET LOCAL statement_timeout = '5000ms'`.

5. **GraphQL and MCP surface.**
   - GraphQL exposes `Query.searchText(query, regex, caseSensitive, repository,
     excludeRepository, path, first): TextSearchResult` with 0-based `line` and `column`
     (matching `Range`). `searchText` carries elevated query cost in `GraphQLApi` and is
     excluded from CI bearer access by `ciOperationGate`.
   - `McpQueries.SearchText` registers the persisted query, and `horizon-tools.smithy`
     exposes it as the read-only MCP tool `search_text` with 1-based `line` and `column`
     (and `horizon mcp search_text` automatically via `McpToolCommands`).
   - `path` supports both case-insensitive substrings (`db/migration/`, `build.sbt`) and
     globs (`*.conf`, `V?__*.sql`).

## Consequences

- Agents and GraphQL callers can search configs, migrations, build files, docs, and source
  code across all visible repositories with no additional infrastructure beyond Postgres
  and S3.
- Postgres disk usage grows by one TOAST-compressed copy plus GIN trigram postings per
  distinct `branch_head` text content per repository. For very large estates or heavy
  punctuation-only regex workloads, the two-tier boundary allows swapping Tier 1 to a
  dedicated index (e.g. Zoekt) later without changing the GraphQL or MCP surface.
- Repositories ingested before V15 have no `source_text_search` rows until their next
  `branch_head` upload; nothing is migrated out-of-band.
- Anything new that writes or deletes `source_text` rows must preserve the grace-period
  claim invariant of ADR 0033 and keep `source_text_search` scoped to `branch_head`
  snapshots.
