# 0002: Streaming SCIP ingest with per-document commits and atomic visibility flip

- **Status**: Accepted
- **Date**: 2026-11-24

## Context

Aggregated `index.scip` files produced by `scip-java` can be hundreds of megabytes and are not a single monolithic `Index` message — the aggregator concatenates a metadata-only `Index` with one `Index` per document in nondeterministic order (`docs/scip-notes.md` §1). Materializing an entire index in JVM heap or holding a single Postgres transaction open for the full ingest would cause OOMs and vacuum/lock contention.

## Decision

1. **Streaming reader (`modules/scip-index`)**: `ScipIndexReader.open` streams directly from an `InputStream` (backed by `fs2.io.toInputStreamResource` over `ObjectStore.read`) and walks top-level protobuf fields with `CodedInputStream`, yielding one `ScipDocument` at a time.
2. **One transaction per document (`SnapshotIngest`)**: Each document's occurrence blob is written to S3 *before* its `document` row commits so no committed row ever points at a missing blob. Symbols are interned in sorted `symbol_hash` order to prevent deadlocks between concurrent workers.
3. **Atomic visibility flip**: Snapshots start in `status = 'ingesting'`. Every read query filters `snapshot.status = 'ready'`. After all documents and package links finish, a single tiny transaction supersedes previous `ready` snapshots for the same `(repo_id, ref, tool_name)` and flips the new snapshot to `ready`.
4. **Idempotent replacement**: `(repo_id, commit_sha, tool_name)` is unique; re-ingesting replaces the prior row and best-effort deletes its `snapshots/<old_id>/` S3 prefix.

## Consequences

- Peak worker memory scales with the largest single document rather than the entire upload.
- Nothing in the system may assume deterministic document ordering.
- Every read path in `resolution` and `api` **must** filter `snapshot.status = 'ready'`; omitting that filter exposes half-ingested or failed snapshots.
- If a re-ingest of an already-`ready` `(repo_id, commit_sha, tool_name)` fails mid-flight after `replaceSnapshot`, that commit has no `ready` row until a retry succeeds.
