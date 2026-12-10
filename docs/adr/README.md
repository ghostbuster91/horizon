# Architecture Decision Records (ADRs)

This directory records the architectural decisions made in Horizon — the context, the decision itself, and the trade-offs/consequences — so future changes do not accidentally undo load-bearing invariants.

## Index

| ADR | Title | Status |
| --- | --- | --- |
| [0001](0001-postgres-and-s3-tiered-storage.md) | Postgres + S3 two-tier storage instead of a graph database | Accepted (the `release` profile superseded by 0038) |
| [0002](0002-streaming-ingest-and-atomic-snapshot-flip.md) | Streaming SCIP ingest with per-document commits and atomic visibility flip | Accepted |
| [0003](0003-bare-git-mirrors-via-jgit.md) | Bare local git mirrors read via JGit | Superseded by 0014 |
| [0004](0004-postgres-job-queue-and-worker-lifecycle.md) | Postgres `SKIP LOCKED` job queue, retry backoff, heartbeats, and reaping | Accepted |
| [0005](0005-consumption-driven-retention-and-gc.md) | Retention policy and consumption-driven release GC (`SnapshotGc`) | Accepted (a `ready` snapshot of a finished ref is retired by 0028; which consumers count, which release is kept and for how long by 0050; consumption through aliases by 0051) |
| [0006](0006-text-check-enums-and-flyway-migrations.md) | `text` + `CHECK` enumerations and startup Flyway migrations | Accepted |
| [0007](0007-auth-and-acl-model.md) | GHE OAuth sessions, Actions OIDC + scoped upload tokens, and ACL short-circuits | Accepted (item 3 superseded by 0013 and 0015, upload visibility by 0018, session lifetime by 0022, the session cipher's key by 0024, an Actions token's reach narrowed by 0025 and extended to sync repositories by 0029) |
| [0008](0008-unified-cli-and-ci-upload-flow.md) | Unified CLI binary, CI uploader, and non-Actions token bootstrap | Accepted (`repo register` visibility superseded by 0018) |
| [0009](0009-operational-readiness-probes-rate-limits-and-cors.md) | Operational readiness — health probes, ad-hoc rate limiting, CORS, and SLF4J logging | Accepted |
| [0010](0010-lsp-server.md) | An LSP server over the Horizon API (`horizon lsp`) | Accepted (library superseded by 0012, session lifetime by 0022) |
| [0011](0011-mcp-server.md) | An MCP server for coding agents (`horizon mcp`) | Accepted |
| [0012](0012-lsp-on-lsp-smithy.md) | The LSP on lsp-smithy and jsonrpclib 0.2, not Langoustine | Accepted |
| [0013](0013-private-repository-access.md) | Private repositories, from GHE grants resolved once per request | Accepted (a CI bearer's read of its snapshot superseded by 0020, grants by name by 0023) |
| [0014](0014-source-text-from-upload.md) | Source text is supplied by `horizon upload`, not by a git mirror | Accepted (only what the index names, and per-snapshot text storage, superseded by 0033) |
| [0015](0015-internal-repositories-for-signed-in-users.md) | Internal repositories are visible to signed-in humans only | Accepted (a CI bearer's read of its snapshot superseded by 0020) |
| [0016](0016-verified-postgres-tls-and-optional-bucket-provisioning.md) | Verified TLS to Postgres, and bucket provisioning that is optional and non-destructive | Accepted |
| [0017](0017-rds-iam-database-authentication.md) | RDS IAM authentication, with a password made per connection | Accepted |
| [0018](0018-repository-visibility-from-ghe.md) | A repository's visibility comes from GHE, never from the uploader | Accepted (extended between uploads by 0021; a renamed repository's row by 0023; an Actions upload's commit and ref by 0025; a sync repository's uploads by 0029) |
| [0019](0019-postgres-connections-fail-on-silence-not-idleness.md) | Postgres connections fail on an unanswered request, never on idleness | Accepted |
| [0020](0020-upload-credentials-read-job-progress-only.md) | An upload credential reads its job's progress, never the snapshot | Accepted (whether its upload is already indexed by 0030; an artifact indexer's claims by 0037) |
| [0021](0021-visibility-between-uploads.md) | Between uploads, a repository's visibility can only tighten | Accepted (a renamed or transferred repository's row superseded by 0023; pull-request and branch-deletion events added by 0028) |
| [0022](0022-sessions-last-24-hours.md) | A session lasts 24 hours | Accepted |
| [0023](0023-a-repository-is-ghes-id-not-its-name.md) | A repository is GHE's id for it, not its name | Accepted (a Maven artifact has none, 0037) |
| [0024](0024-session-cipher-keys-in-kms.md) | Session cipher keys wrapped by KMS, versioned, and bound to their row | Accepted |
| [0025](0025-actions-uploads-bound-to-commit-and-ref.md) | An Actions upload is for the commit and ref its job ran for | Accepted (a sync repository's job by 0029) |
| [0026](0026-what-may-replace-a-commits-snapshot.md) | What a protected ref uploaded, a branch or a pull request does not replace | Accepted (a release at a branch's commit by 0050; the key without a tool by 0049) |
| [0027](0027-references-from-default-branch-heads.md) | Across repositories, a repository's references are its default branch's | Accepted (a Maven artifact's by 0038) |
| [0028](0028-retiring-the-snapshot-of-a-finished-ref.md) | The last snapshot of a ref that stops uploading is retired | Accepted |
| [0029](0029-sync-repository-uploads-for-its-organization.md) | A sync repository uploads for the rest of its organization | Accepted |
| [0030](0030-skipping-an-upload-whose-snapshot-is-there.md) | An uploader may ask whether its upload's snapshot is already there | Accepted (asked without a tool since 0049; a release mark by 0050) |
| [0031](0031-ranges-that-describe-no-text.md) | scalac's backwards ranges are decoded; any other range that describes no text is dropped and recorded | Accepted |
| [0032](0032-logging-context-and-telemetry.md) | Log lines carry their request's or job's context, and telemetry goes through otel4s | Accepted (extended with JVM, Cats Effect, and DB size metrics by 0040) |
| [0033](0033-every-tracked-file-stored-once-per-content.md) | Every tracked file is uploaded, and a repository's texts are stored once per content | Accepted |
| [0034](0034-client-startup-from-a-build-time-cds-archive.md) | The client commands start from a class-data-sharing archive made at build time | Accepted |
| [0035](0035-browser-extension-for-ghe-file-views.md) | A browser extension makes GHE's file view navigable | Accepted (its query hashing superseded by 0042) |
| [0036](0036-a-snapshots-resolved-dependencies.md) | A snapshot records its build's resolved dependencies, sent by `horizon upload` | Accepted |
| [0037](0037-maven-artifacts-indexed-from-what-they-published.md) | A library from a Maven repository is indexed from what it published | Accepted (how an artifact is indexed superseded by 0043) |
| [0038](0038-a-release-keeps-what-a-branch-head-keeps.md) | A release keeps its occurrences and postings | Accepted (its exception for `package_consumed_by` ended by 0050) |
| [0039](0039-cross-repo-text-search.md) | Cross-repository text search over `source_text` with Postgres `pg_trgm` and RE2J | Accepted |
| [0040](0040-jvm-runtime-and-database-size-metrics.md) | JVM runtime, Cats Effect runtime, and database size metrics | Accepted |
| [0041](0041-an-admin-panel-served-by-the-api.md) | An admin panel, in Scala.js, served by the api from its own jar | Accepted |
| [0042](0042-web-clients-take-query-hashes-from-the-api.md) | Web clients take persisted-query hashes from the API | Accepted |
| [0043](0043-artifacts-indexed-by-scip-java-index-artifact.md) | An artifact is indexed by `scip-java index-artifact` | Accepted |
| [0044](0044-indexes-from-scip-go.md) | Indexes from scip-go | Accepted (the declared tool superseded by 0049) |
| [0045](0045-external-symbols-relationships-only.md) | An external symbol's relationships are ingested, and nothing else of it | Accepted |
| [0046](0046-a-document-records-whether-git-tracks-it.md) | A document records whether git tracks its file, as `horizon upload` sees it | Accepted |
| [0047](0047-locations-open-on-their-code-host-or-in-horizon.md) | A location opens on its code host when that has a page for it, and in Horizon's viewer always | Accepted |
| [0048](0048-generated-code-implements-its-schema.md) | Generated code implements the schema it was generated from | Accepted (Horizon's part, the scheme in `symbol_key`, is implemented; the schema indexer and the bridge are not written; a shape several artifacts carry by 0051) |
| [0049](0049-one-snapshot-per-commit.md) | A commit has one snapshot, and `horizon upload` merges a job's indexes | Accepted |
| [0050](0050-a-snapshot-can-be-a-head-and-a-release.md) | A snapshot can be a branch's head and a release | Accepted |
| [0051](0051-package-aliases.md) | A repository says which package names are one package | Accepted |
| [0052](0052-approving-an-artifact-approves-its-other-builds.md) | Approving an artifact approves its other builds | Accepted |
| [0053](0053-a-repository-that-publishes-nothing-says-so.md) | A repository that publishes nothing says so, and a symbol can be asked about in a repository | Accepted |

## Conventions

- **Filename**: `NNNN-short-kebab-title.md` (four-digit zero-padded sequence number).
- **Status values**: `Proposed`, `Accepted`, `Superseded by NNNN`, `Deprecated`.
- **Immutability**: Once `Accepted`, do not silently rewrite history; supersede with a new ADR and link both ways.
- **When to add one**: Any change to storage layout, schema invariants, ingest/worker semantics, auth/ACL boundaries, external integrations, or module boundaries.

## Template

```markdown
# NNNN: Short title

- **Status**: Proposed | Accepted | Superseded by NNNN | Deprecated

## Context

What problem or constraint prompted this decision?

## Decision

What did we choose and why?

## Consequences

What gets easier, what gets harder, and what invariants must future code preserve?
```
