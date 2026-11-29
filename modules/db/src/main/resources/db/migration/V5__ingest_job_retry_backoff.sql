-- Delayed retry support for the ingest job queue: transient failures requeue with
-- exponential backoff (`next_attempt_at`) so a momentary blip doesn't burn all attempts
-- in a tight loop.
ALTER TABLE ingest_job
    ADD COLUMN next_attempt_at timestamptz NOT NULL DEFAULT now();

-- Replace the partial queue index so `claim` scans eligible (`next_attempt_at <= now()`)
-- queued jobs in order. Kept under the same index name (`ingest_job_queue`) that
-- SchemaMigrationSuite asserts.
DROP INDEX ingest_job_queue;
CREATE INDEX ingest_job_queue
    ON ingest_job (next_attempt_at, created_at)
    WHERE status = 'queued';
