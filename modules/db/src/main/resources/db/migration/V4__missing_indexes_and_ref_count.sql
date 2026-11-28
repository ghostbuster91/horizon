-- Four missing indexes, found by their absence: each is a sequential scan over a table
-- this system is meant to let grow without bound, not a slow query the suite caught.
--
--   * ingest_job has a `snapshot_id` foreign key (ON DELETE SET NULL) but no index on it,
--     so every snapshot GC delete scans the whole job table to find the rows to null out.
--   * the claim loop's reaper looks for jobs stuck `running` past their lease; without an
--     index that scan is over every row ever claimed, not just the live ones. Partial,
--     same reasoning as `session_live` below.
--   * symbol_relationship's primary key leads with `snapshot_id`, so "what does this
--     symbol reference" (`from_symbol_id` alone, no snapshot) cannot use it — only the
--     reverse edge (`symbol_relationship_by_target`) had an index.
--   * `session` has no index at all on `expires_at`: a future reaper for expired sessions
--     would otherwise scan every row, live and dead alike.
CREATE INDEX ingest_job_by_snapshot ON ingest_job (snapshot_id);
CREATE INDEX ingest_job_reaping ON ingest_job (claimed_at) WHERE status = 'running';
CREATE INDEX symbol_relationship_by_from ON symbol_relationship (from_symbol_id);
CREATE INDEX session_by_expiry ON session (expires_at);

-- `ref_count` is the number of occurrences ingest recorded for (symbol, document), and
-- that count includes the occurrence that is itself the definition, not just references
-- to it. A document that only *defines* a symbol — no caller, no other reference, in that
-- file — is therefore a real and legitimate `ref_count` of 0 once the counting is fixed to
-- exclude the defining occurrence; `CHECK (ref_count > 0)` would reject that row outright.
-- Relaxed rather than dropped: still an integer, still never negative.
ALTER TABLE symbol_document DROP CONSTRAINT symbol_document_ref_count_check;
ALTER TABLE symbol_document ADD CONSTRAINT symbol_document_ref_count_check CHECK (ref_count >= 0);

COMMENT ON COLUMN symbol_document.ref_count IS
    'Occurrences of this symbol in this document that are references to it — the '
    'defining occurrence itself is not a reference and must not be counted here. Can '
    'legitimately be 0 for a document that only defines the symbol; has_definition is '
    'what records that a definition exists, independent of this count.';
