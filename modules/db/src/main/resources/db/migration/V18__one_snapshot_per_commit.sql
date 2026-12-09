-- ADR 0049: a commit has one snapshot, whatever indexed it.
--
-- The key was (repo_id, commit_sha, tool_name), so that two indexers could each upload a
-- commit from a job of their own. Nothing that reads a snapshot knows about tools: a
-- `horizon:` URI, the viewer's URL and an editor's nearest indexed ancestor all name
-- (repo, commit, path), and took whichever tool's snapshot was indexed last. Now
-- `horizon upload` merges a job's indexes into one, and the key is (repo_id, commit_sha).

-- One snapshot of a commit that has several: a `ready` one over any other, then the one
-- indexed last. The others go with everything that cascades from them. Their objects
-- stay in the bucket, which a migration cannot reach.
DELETE FROM snapshot s
 USING (SELECT id,
               row_number() OVER (
                 PARTITION BY repo_id, commit_sha
                 ORDER BY (status = 'ready') DESC, indexed_at DESC NULLS LAST, id DESC
               ) AS rn
          FROM snapshot) ranked
 WHERE ranked.id = s.id
   AND ranked.rn > 1;

-- Two tools could also each hold a `ready` head of one ref, at different commits. A ref
-- has one head now, the one indexed last: the others are superseded here, as the next
-- upload on the ref would have left them (`SnapshotWriter.supersedePrevious`).
UPDATE snapshot s
   SET status = 'superseded'
  FROM (SELECT id,
               row_number() OVER (
                 PARTITION BY repo_id, ref
                 ORDER BY indexed_at DESC NULLS LAST, id DESC
               ) AS rn
          FROM snapshot
         WHERE status = 'ready') ranked
 WHERE ranked.id = s.id
   AND ranked.rn > 1;

-- A snapshot's tools are a list, and describe it only: one row per index `horizon upload`
-- merged into it. Nothing may key, scope or choose a snapshot by a tool again.
CREATE TABLE snapshot_tool (
    snapshot_id bigint NOT NULL REFERENCES snapshot ON DELETE CASCADE,
    name        text   NOT NULL,
    version     text   NOT NULL,
    PRIMARY KEY (snapshot_id, name, version)
);

INSERT INTO snapshot_tool (snapshot_id, name, version)
SELECT id, tool_name, tool_version FROM snapshot;

-- Dropping the column drops the unique constraint it was part of.
ALTER TABLE snapshot DROP COLUMN tool_name;
ALTER TABLE snapshot DROP COLUMN tool_version;

-- §4 item 5, with the new key: a CI retry re-uploading the same commit replaces.
ALTER TABLE snapshot ADD CONSTRAINT snapshot_repo_commit UNIQUE (repo_id, commit_sha);

-- The declared tool is gone (decision 6). It was a second copy of the snapshot's key,
-- kept in step with the index by the worker; the key has no tool in it now.
ALTER TABLE index_upload DROP COLUMN tool_name;

-- What `createIndexUpload` said made the index, each merged index's tool, until the
-- worker has made the list the snapshot's. An upload that sent none (one that bypassed
-- the CLI) has no rows, and its snapshot gets the one tool its index's metadata names.
CREATE TABLE index_upload_tool (
    upload_id uuid NOT NULL REFERENCES index_upload ON DELETE CASCADE,
    name      text NOT NULL CHECK (name <> ''),
    version   text NOT NULL,
    PRIMARY KEY (upload_id, name, version)
);
