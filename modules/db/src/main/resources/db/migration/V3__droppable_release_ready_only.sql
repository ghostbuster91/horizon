-- Fix droppable_release_snapshot so in-flight (`pending` / `ingesting`) release snapshots
-- are never reported as droppable before ingest has finished writing `package_provided_by`
-- and flipped them to `ready`.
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
         JOIN package_consumed_by pc ON pc.package_id = pp.package_id
         JOIN snapshot consumer     ON consumer.id = pc.snapshot_id AND consumer.status = 'ready'
        WHERE pp.snapshot_id = s.id
          AND consumer.id <> s.id
   );
