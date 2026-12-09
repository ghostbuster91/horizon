-- ADR 0050: a snapshot can be a branch's head and a release.
--
-- A commit has one snapshot, with one `ref` and one `kind`. A tag put on a commit a branch
-- already uploaded made the snapshot the tag's release, and the branch lost its head until
-- its next upload; the other order lost the release. `release_ref` is the tag a branch
-- head also is the release of:
--
--   kind         ref         release_ref   the snapshot is
--   branch_head  the branch  null          the branch's head
--   branch_head  the branch  the tag       the branch's head and the tag's release
--   release      the tag     null          the tag's release
--
-- A snapshot is a release when its kind is `release` or it has a `release_ref`, so
-- `kind = 'release'` alone no longer finds every release. When such a head stops being
-- one (a newer snapshot on its ref, the ref going away, idleness), it stays `ready` and
-- becomes the third row: `HeadEnding` in the ingest module is the one statement for that.
ALTER TABLE snapshot
    ADD COLUMN release_ref text CHECK (release_ref IS NULL OR kind = 'branch_head');

-- "Is this tag's release there" and "which head carries this tag" both ask by tag.
CREATE INDEX snapshot_release_ref ON snapshot (repo_id, release_ref) WHERE release_ref IS NOT NULL;

-- Decision 7: a release is kept one `releaseGracePeriod` at a time. A version is
-- published before it is used, so a release has to outlive the wait for its first
-- consumer. Null on anything that is not a plain release, and on a release `SnapshotGc`
-- has not seen yet: its next pass starts the first period, so that the length of a
-- period is the worker's setting alone and nothing that makes a release (an ingest, the
-- webhook that ends a head) has to know it. Every release that existed before this
-- migration gets its first period that way too.
ALTER TABLE snapshot ADD COLUMN kept_until timestamptz;

-- Decision 5: every snapshot records `package_consumed_by` now, a release too, so that a
-- snapshot can gain or lose a head without being ingested again. Consumption is read from
-- heads: that is what this view counted already, since no release recorded any.
CREATE OR REPLACE VIEW unprovided_package AS
SELECT p.id                                AS package_id,
       p.name,
       p.version,
       count(DISTINCT consumer.id)         AS consumer_snapshots,
       count(DISTINCT consumer.repo_id)    AS consumer_repos
  FROM package p
  JOIN package_consumed_by pc ON pc.package_id = p.id
  JOIN snapshot consumer     ON consumer.id = pc.snapshot_id
                            AND consumer.status = 'ready'
                            AND consumer.kind = 'branch_head'
 WHERE p.name NOT IN ('jdk', 'github.com/golang/go/src')
   AND NOT EXISTS (
       SELECT 1
         FROM package_provided_by pp
         JOIN snapshot provider ON provider.id = pp.snapshot_id AND provider.status = 'ready'
        WHERE pp.package_id = p.id
   )
 GROUP BY p.id, p.name, p.version;

-- Decision 6: a release is kept for a package only when the exact step (spec §2 step 3)
-- would choose it. It is kept while a head consumes a package it provides, and no default
-- branch's head, and no release indexed later, provides that package at that version:
-- resolution takes those first, so this one would never be read for it. Without the
-- second half, one consumer of a package that did not change for a year keeps every
-- release of a repository of many packages made in that year.
--
-- Still plain releases only (`kind = 'release'`): a head that carries a release is kept
-- as a head.
CREATE OR REPLACE VIEW droppable_release_snapshot AS
SELECT s.id AS snapshot_id,
       s.repo_id,
       s.commit_sha,
       s.ref
  FROM snapshot s
 WHERE s.kind = 'release'
   AND s.status = 'ready'
   AND NOT EXISTS (
       SELECT 1
         FROM package_provided_by pp
        WHERE pp.snapshot_id = s.id
          AND EXISTS (
              SELECT 1
                FROM package_consumed_by pc
                JOIN snapshot consumer ON consumer.id = pc.snapshot_id
               WHERE pc.package_id = pp.package_id
                 AND consumer.status = 'ready'
                 AND consumer.kind = 'branch_head'
          )
          AND NOT EXISTS (
              SELECT 1
                FROM package_provided_by other
                JOIN snapshot o ON o.id = other.snapshot_id
                JOIN repo r     ON r.id = o.repo_id
               WHERE other.package_id = pp.package_id
                 AND o.id <> s.id
                 AND o.status = 'ready'
                 AND (
                      (o.kind = 'branch_head' AND o.ref = 'refs/heads/' || r.default_branch)
                   OR ((o.kind = 'release' OR o.release_ref IS NOT NULL)
                       AND (COALESCE(o.indexed_at, o.created_at), o.id)
                         > (COALESCE(s.indexed_at, s.created_at), s.id))
                 )
          )
   );
