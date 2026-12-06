-- ADR 0033: a repository's source texts are stored once per content, not once per snapshot.
--
-- Since `horizon upload` sends every tracked file of the commit, and not only the indexed
-- ones, each snapshot would otherwise store its own copy of nearly the whole repository,
-- and a `release` keeps its copy indefinitely. Consecutive snapshots of a repository share
-- almost every file, so a text is stored once per repository and git blob id, at
-- `repos/<repo_id>/sources/<git_blob_sha>/<uuid>.zst`, and every document with that
-- content points at it. The generation UUID gives each row lifecycle its own object key
-- so a delayed GC object delete after the row is removed can never delete a re-claimed
-- row's object.
--
-- Per repository, not across them: whether a text is already stored must not tell an
-- upload for one repository anything about another's files, and per repository it never
-- has to, since a repository's objects are only ever reached through its own documents.
--
-- One row per stored object. The object is written after its row and before any document
-- names it:
--
--   1. Ingest claims the row (INSERT ... ON CONFLICT DO UPDATE), which also sets
--      `last_used_at`. A new row is not yet `stored`.
--   2. When it is not `stored`, ingest writes the object, then marks the row `stored`.
--      A second ingest racing for the same text writes the same bytes to the same key.
--   3. The document row names it by `source_text_id`, in the document's own transaction.
--
-- SnapshotGc deletes a row that no document names and that has not been claimed for its
-- grace period, then the object. The grace period is what keeps a row claimed in step 1
-- from being swept before step 3 names it; the foreign key is what makes a document naming
-- a swept row fail, to be retried, rather than point at nothing.
CREATE TABLE source_text (
    id           bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    repo_id      bigint      NOT NULL REFERENCES repo ON DELETE CASCADE,
    -- git's blob id for the text, as `document.git_blob_sha` records it (V6).
    git_blob_sha text        NOT NULL CHECK (git_blob_sha ~ '^[0-9a-f]{40}$'),
    uri          text        NOT NULL,
    stored       boolean     NOT NULL DEFAULT false,
    last_used_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (repo_id, git_blob_sha)
);

CREATE INDEX source_text_by_last_used ON source_text (last_used_at, id);

-- `source_uri` (V6) stays what the API reads: for a document written from now on it is the
-- uri of its `source_text` row; for one written before, the per-snapshot object
-- (`snapshots/<id>/sources/<path>.zst`) that SnapshotGc's prefix delete still removes.
ALTER TABLE document
    ADD COLUMN source_text_id bigint REFERENCES source_text;

-- For SnapshotGc's "does any document still name this text?".
CREATE INDEX document_by_source_text ON document (source_text_id)
    WHERE source_text_id IS NOT NULL;
