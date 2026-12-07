-- ADR 0039: cross-repository text search over unique `source_text` rows using Postgres's
-- `pg_trgm` GIN index (V1 already installs `pg_trgm`).
--
-- Kept in a 1:1 sibling table rather than a column on `source_text` so:
--   1. `source_text` tuples stay small and HOT-updatable when `claimSourceText` bumps
--      `last_used_at` on re-uploads, without churning the GIN index.
--   2. `release`-only `source_text` rows (which `search_text` never searches, per ADR 0027)
--      need no search row and do not bloat the GIN index.
--   3. Deleting an unreferenced `source_text` row in `SnapshotGc` cascades automatically.
--
-- Candidate filtering runs in Postgres (trigrams + ACLs + default-branch-head scope + path
-- filter); the API fetches only the top-K candidate blobs from S3 (`source_uri`) to verify
-- exact/RE2 regex matches and extract line numbers and snippets.
CREATE TABLE source_text_search (
    source_text_id bigint PRIMARY KEY REFERENCES source_text ON DELETE CASCADE,
    content        text   NOT NULL
);

CREATE INDEX source_text_search_trgm
    ON source_text_search USING gin (content gin_trgm_ops);
