# 0001: Postgres + S3 two-tier storage instead of a graph database

- **Status**: Accepted
- **Date**: 2026-11-24

## Context

Horizon serves cross-repository code intelligence (go-to-definition, find-references, find-implementations, hover) across a large self-hosted GHE estate. A single large snapshot produces tens of millions of individual symbol occurrences, while most navigation queries are one-hop index lookups (`position -> symbol`, `symbol -> definition`, `symbol -> references`). Only type-hierarchy walks are recursive, and Java inheritance depths are shallow.

## Decision

Store the symbol graph and coarse postings in **PostgreSQL 16** and store precise per-document occurrence ranges in **S3-compatible object storage** (Garage in dev/test):

1. **Tier 1 (Postgres)**:
   - `symbol` holds the shared vocabulary keyed by two distinct 128-bit digests:
     - `symbol_hash` (exact, version included; repo-scoped for `. .` sentinel symbols) for definition resolution.
     - `symbol_key` (version-stripped) for cross-version reference aggregation.
   - `definition` stays fully precise in Postgres (small cardinality, hot path for go-to-definition).
   - `symbol_document` stores one coarse posting per `(symbol, document)` (`ref_count`, `has_definition`), hash-partitioned by `repo_id` into 16 partitions so repository/snapshot GC stays partition-local.
   - `symbol_relationship` stores snapshot-scoped edges (`from_symbol_id`, `to_symbol_id`, bit-packed `flags`) so transitive implementation walks run via recursive CTE.
2. **Tier 2 (Object storage)**:
   - Each `branch_head` document's full occurrence list is encoded against a per-document symbol dictionary using scodec and zstd (`modules/occurrence-blob`, `.hzob`), stored at `snapshots/<snapshot_id>/occurrences/<relative_path>.hzob` and fetched only when a file is opened.
3. **Two snapshot profiles (`snapshot.kind`)**:
   - `branch_head`: full data (definitions, postings, relationships, occurrence blobs), aggressively GC'd.
   - `release`: definitions, relationships, and `package_provided_by` only (no postings, no occurrence blobs, no `package_consumed_by`), retained as long as any ready snapshot consumes the package version.

## Consequences

- Avoids operating a separate graph database while keeping Postgres table sizes bounded.
- `symbol_hash` and `symbol_key` must never be conflated: definition lookups use `symbol_hash` first (falling back to `symbol_key` ranked by `VersionOrder`), while reference aggregation uses `symbol_key`.
- Because `symbol_document` is hash-partitioned into 16 partitions, changing the modulus later requires rebuilding partitions.
- Release snapshots cannot be browsed file-by-file unless promoted/re-ingested from their permanent raw upload.
