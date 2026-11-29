-- ADR 0014: file contents come from the index, filled in by `horizon upload` from the CI
-- checkout, instead of from a bare git mirror on the server.
--
-- Each document's text is stored as its own zstd object under the snapshot's prefix
-- (`snapshots/<id>/sources/<path>.zst`), so SnapshotGc's prefix delete removes it with the
-- snapshot. Written for both snapshot kinds: a `release` has no occurrence blobs, but
-- jumping into one must still show the file.
--
-- Null when the index carried no text for the document: the CLI could not find the file,
-- the upload bypassed the CLI, or the snapshot predates this migration. Until the mirror
-- is removed, the API falls back to it for those.
ALTER TABLE document
    ADD COLUMN source_uri text;

-- `git_blob_sha` and `line_count` keep their meaning (V1): git's blob id for the file and
-- its line count. They are now computed from the uploaded text when there is one, and
-- read from the mirror only when there is not.
