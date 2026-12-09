# 0005: Retention policy and consumption-driven release GC (`SnapshotGc`)

- **Status**: Accepted (which consumers its views count, which release is kept for a package and for how long, by [0050](0050-a-snapshot-can-be-a-head-and-a-release.md); consumption read through package aliases by [0051](0051-package-aliases.md))

## Context

Branch-head snapshots supersede continuously and would exhaust Postgres and S3 if kept forever. Conversely, count-based retention ("keep last K releases") breaks exact cross-repo navigation for lagging services still pinned to an older library release. Auth and upload tables (`index_upload`, `oauth_attempt`, `session`) also accumulate expired rows over time.

## Decision

Implement periodic housekeeping in `SnapshotGc` (`modules/ingest`), executed by the worker role's maintenance loop alongside stale-job reaping, plus S3 bucket lifecycle rules provisioned at startup (`Buckets.provision`):

1. **Raw uploads (S3 lifecycle)**:
   - `uploads/expiring/<id>/index.scip` (`branch_head`) is expired by the bucket lifecycle rule (`HORIZON_S3_RAW_UPLOAD_RETENTION_DAYS`, default 30).
   - `uploads/permanent/<id>/index.scip` (`release`) is excluded from bucket expiration.
2. **`branch_head` snapshots**:
   - Always retain `status = 'ready'` snapshots.
   - On each repo's `default_branch` (matching both `refs/heads/<branch>` and `<branch>`), retain the newest `defaultBranchRetainCount` (default 3) snapshots per `(repo_id, ref, tool_name)`.
   - On non-default branches, drop all `superseded` snapshots.
   - Always delete `snapshots/<id>/` in object storage *before* deleting the `snapshot` row so a transient S3 error does not orphan blobs.
3. **`failed` snapshots**: Drop after `failedRetention` (default 24h), deleting any partial `snapshots/<id>/` blobs first.
4. **`release` snapshots (consumption-driven)**:
   - Query `droppable_release_snapshot` (`V3`: `kind = 'release' AND status = 'ready'` with no ready consumer snapshot depending on any package it provides) filtered by `indexed_at < now() - releaseGracePeriod` (default 1h).
   - Re-check membership in `droppable_release_snapshot` inside the `DELETE` statement to close TOCTOU races if a consumer flips to `ready` concurrently. Leave permanent raw uploads intact.
5. **Control-plane & auth sweeps**:
   - Transition expired `awaiting_upload` rows in `index_upload` to `abandoned`.
   - Delete expired `oauth_attempt` rows and expired `session` rows older than `sessionExpiredRetention` (default 7d).

## Consequences

- `symbol` rows are intentionally *not* cascade-deleted by snapshot GC because they form a shared cross-repo vocabulary; orphan symbol cleanup, if ever needed, is a separate offline concern.
- Release GC automatically protects every version any live consumer depends on without manual pinning.
- Because S3 prefix deletion runs before the DB row delete, `deletePrefix` must remain idempotent under retries.
