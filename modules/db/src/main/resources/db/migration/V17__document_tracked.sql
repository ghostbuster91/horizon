-- ADR 0046: whether git tracks a document's file at its snapshot's commit.
--
-- An index names the files the compiler read, and some of those the build wrote: generated
-- sources, under `target/` or `build/`. Horizon has their text (ADR 0014), so an editor
-- opens them, but no code host has a page for them, and a link there is a 404. Only the
-- checkout knows which they are, so `horizon upload` asks git and sends the indexed paths
-- it does not track as `createIndexUpload`'s `untrackedPaths`.
--
-- `untracked_paths` stages that list until the worker has made it the documents'. Null is
-- "not known" (an older CLI, an upload that bypassed it or skipped the fill, a source root
-- with no git checkout), never "none", which is an empty array. An array on the row, not
-- a table: it is only ever read whole, by the one job, and `SnapshotGc` sets it back to
-- null once that job is finished or the upload is abandoned.
ALTER TABLE index_upload ADD COLUMN untracked_paths text[];

-- Null for every document from before, and for every document of an upload that sent no
-- list: not known. A file `horizon upload` added because the index did not name it (ADR
-- 0033) came from git's own tree, so it is always `true` when the list is known.
ALTER TABLE document ADD COLUMN tracked boolean;
