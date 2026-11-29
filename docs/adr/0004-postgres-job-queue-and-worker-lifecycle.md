# 0004: Postgres `SKIP LOCKED` job queue, retry backoff, heartbeats, and reaping

- **Status**: Accepted
- **Date**: 2026-11-26

## Context

Ingest jobs arrive from CI at bursty rates (merges, release tags, retries) and run for seconds to minutes per repository. Adding Kafka or an external broker before throughput requires it introduces operational complexity, while a naive table-backed queue risks duplicate execution, hot retry loops on transient errors, wasted retries on corrupt inputs, or jobs stranded forever in `running` after a worker crash or `SIGTERM`.

## Decision

Use a Postgres-backed queue (`index_upload` + `ingest_job`) consumed by `IngestWorker` with the following guarantees:

1. **Direct-to-S3 uploads**: `createIndexUpload` issues a presigned PUT (signing `host` alone); `finalizeIndexUpload` verifies actual size via `ObjectStore.stat` before idempotently inserting one `ingest_job` (`ON CONFLICT (upload_id) DO NOTHING`).
2. **Atomic claim**: `IngestJobs.claim` uses a single `WITH next AS (SELECT ... WHERE status = 'queued' AND next_attempt_at <= now() ORDER BY next_attempt_at, created_at FOR UPDATE SKIP LOCKED LIMIT 1) UPDATE ... RETURNING` statement backed by the partial index `ingest_job_queue` (`V5`).
3. **Failure classification & exponential backoff**:
   - Permanent failures (`ScipIndexException`, `ObjectStoreError.NotFound`, `GitError.CommitNotFound`, `GitError.InvalidRepoSlug`) transition straight to `failed` on attempt 1.
   - Transient failures requeue with saturating exponential backoff (`next_attempt_at = now() + delay`) up to `maxAttempts`.
4. **Live progress & heartbeats**: `SnapshotIngest` reports `documents_ingested` periodically to `IngestJobs.updateProgress`, which also refreshes `claimed_at = now()` so legitimate large ingests are never falsely reaped.
5. **Graceful cancellation & crash reaping**:
   - `IngestWorker.runOnce` runs inside `IO.uncancelable` + `guaranteeCase`: fiber cancellation (`SIGTERM`) calls `IngestJobs.release`, returning the job to `queued` without consuming an attempt.
   - A background maintenance fiber in `horizon.ingest.Main` periodically calls `IngestJobs.reclaimStale(leaseTimeout, maxAttempts)` (using `V4`'s partial index `ingest_job_reaping`) to recover jobs stranded by OOM/SIGKILL.

## Consequences

- Zero extra messaging infrastructure; all job state transitions are transactional and observable via SQL / GraphQL `ingestJob(id)`.
- Workers must keep `leaseTimeout` comfortably above the maximum time between progress heartbeats (10 documents or git clone time).
- If Postgres is briefly unreachable when `release` or `markFailed` runs, the stale-lease reaper acts as the backstop so no job stays `running` indefinitely.
