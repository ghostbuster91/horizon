-- ADR 0051: a repository says which package names are one package.
--
-- A symbol is joined across repositories by its string, and a consumer writes the package
-- name of the jar it compiled against. The same code under two package names (a library's
-- Scala 2.13 and Scala 3 builds, its JVM and Scala.js ones, a model registry's bundle that
-- copies a namespace's shapes) is then two symbols that nothing joins.
--
-- An alias is a pair of package names, held by a snapshot. It has no version and no
-- direction, and is read when a query runs: no `symbol` row and no posting is written for
-- one, and nothing is re-keyed when one comes or goes.

-- The aliases `createIndexUpload` stated, until the worker has made them the snapshot's.
-- Two names for an alias; with both versions, a copy: package `name_a` at `version_a`
-- carries package `name_b` at `version_b`, unchanged.
CREATE TABLE index_upload_alias (
    upload_id uuid NOT NULL REFERENCES index_upload ON DELETE CASCADE,
    name_a    text NOT NULL CHECK (name_a NOT IN ('', '.')),
    version_a text CHECK (version_a NOT IN ('', '.')),
    name_b    text NOT NULL CHECK (name_b NOT IN ('', '.')),
    version_b text CHECK (version_b NOT IN ('', '.')),
    CHECK (name_a <> name_b),
    CHECK ((version_a IS NULL) = (version_b IS NULL))
);

CREATE UNIQUE INDEX index_upload_alias_once ON index_upload_alias
    (upload_id, name_a, name_b, COALESCE(version_a, ''), COALESCE(version_b, ''));

-- A snapshot's aliases: the ones its upload stated, and the ones ingest inferred from a
-- document that defines one thing under two package names (`inferred`). Nothing reads the
-- two differently. No direction, so the pair is stored smaller name first.
CREATE TABLE snapshot_package_alias (
    snapshot_id bigint  NOT NULL REFERENCES snapshot ON DELETE CASCADE,
    name_a      text    NOT NULL CHECK (name_a NOT IN ('', '.')),
    name_b      text    NOT NULL CHECK (name_b NOT IN ('', '.')),
    inferred    boolean NOT NULL,
    CHECK (name_a < name_b),
    PRIMARY KEY (snapshot_id, name_a, name_b)
);

CREATE INDEX snapshot_package_alias_by_a ON snapshot_package_alias (name_a);
CREATE INDEX snapshot_package_alias_by_b ON snapshot_package_alias (name_b);

-- A copy, stated with its versions: `name_a` at `version_a` carries `name_b` at
-- `version_b`. Kept for the repository, not for the snapshot: a published version does not
-- change, so what it carries outlives the commit that said it. A later statement for the
-- same package, version and carried package replaces it. Only an upload of the default
-- branch or of a release writes one, and rows are never collected.
CREATE TABLE package_copy (
    repo_id   bigint      NOT NULL REFERENCES repo ON DELETE CASCADE,
    name_a    text        NOT NULL CHECK (name_a NOT IN ('', '.')),
    version_a text        NOT NULL CHECK (version_a NOT IN ('', '.')),
    name_b    text        NOT NULL CHECK (name_b NOT IN ('', '.')),
    version_b text        NOT NULL CHECK (version_b NOT IN ('', '.')),
    stated_at timestamptz NOT NULL DEFAULT now(),
    CHECK (name_a <> name_b),
    PRIMARY KEY (repo_id, name_a, version_a, name_b)
);

CREATE INDEX package_copy_by_carrier ON package_copy (name_a, version_a);
CREATE INDEX package_copy_by_carried ON package_copy (name_b, version_b);

-- The snapshots resolution reads (spec §2 step 3): a repository's `ready` default-branch
-- head and its releases, a head that carries one included (ADR 0050).
CREATE VIEW resolvable_snapshot AS
SELECT s.id, s.repo_id
  FROM snapshot s
  JOIN repo r ON r.id = s.repo_id
 WHERE s.status = 'ready'
   AND (s.kind = 'release'
        OR s.release_ref IS NOT NULL
        OR s.ref = 'refs/heads/' || r.default_branch);

-- Decision 8: a copy counts while its repository has a snapshot resolution reads that
-- provides the carried package.
CREATE VIEW package_copy_in_force AS
SELECT c.repo_id, c.name_a, c.version_a, c.name_b, c.version_b
  FROM package_copy c
 WHERE EXISTS (
       SELECT 1
         FROM resolvable_snapshot rs
         JOIN package_provided_by pp ON pp.snapshot_id = rs.id
         JOIN package p             ON p.id = pp.package_id
        WHERE rs.repo_id = c.repo_id
          AND p.name = c.name_b
   );

-- Decision 3: an alias counts while the snapshot that holds it is one resolution reads,
-- and provides one of the two names. Providing one keeps an alias with the code it is
-- about. Nothing is stored about a package beyond that, so a wrong alias is corrected by
-- the next upload. A copy's two names are an alias as well.
--
-- Both ways round, since an alias has no direction: `name` is aliased to `alias`. A pair
-- held twice comes out twice; whoever reads it asks for distinct names.
CREATE VIEW package_alias AS
WITH held AS NOT MATERIALIZED (
    SELECT a.name_a, a.name_b
      FROM snapshot_package_alias a
      JOIN resolvable_snapshot rs ON rs.id = a.snapshot_id
     WHERE EXISTS (
           SELECT 1
             FROM package_provided_by pp
             JOIN package p ON p.id = pp.package_id
            WHERE pp.snapshot_id = a.snapshot_id
              AND p.name IN (a.name_a, a.name_b)
       )
    UNION ALL
    SELECT c.name_a, c.name_b FROM package_copy_in_force c
)
SELECT name_a AS name, name_b AS alias FROM held
UNION ALL
SELECT name_b AS name, name_a AS alias FROM held;

-- Decision 9: retention and the admin's list read through a copy and an alias. A consumer
-- names the package of the jar it compiled against, and the snapshot that answers it
-- provides another, so `package_consumed_by` and `package_provided_by` would never meet.
--
-- What a head's consumption counts as: the package itself, what that version is stated to
-- carry, and the same version of each package aliased to it. Heads only (ADR 0050).
CREATE VIEW head_consumption AS
SELECT pc.package_id, pc.snapshot_id
  FROM package_consumed_by pc
  JOIN snapshot c ON c.id = pc.snapshot_id AND c.status = 'ready' AND c.kind = 'branch_head'
UNION ALL
SELECT carried.id AS package_id, pc.snapshot_id
  FROM package_consumed_by pc
  JOIN snapshot c ON c.id = pc.snapshot_id AND c.status = 'ready' AND c.kind = 'branch_head'
  JOIN package p ON p.id = pc.package_id
  JOIN package_copy_in_force cp ON cp.name_a = p.name AND cp.version_a = p.version
  JOIN package carried ON carried.name = cp.name_b AND carried.version = cp.version_b
UNION ALL
SELECT twin.id AS package_id, pc.snapshot_id
  FROM package_consumed_by pc
  JOIN snapshot c ON c.id = pc.snapshot_id AND c.status = 'ready' AND c.kind = 'branch_head'
  JOIN package p ON p.id = pc.package_id
  JOIN package_alias a ON a.name = p.name
  JOIN package twin ON twin.name = a.alias AND twin.version = p.version;

-- ADR 0050's view, with consumption read through `head_consumption`. Without it a model
-- registry's releases have no consumer (its consumers name a bundle, its releases provide
-- the namespaces), and each is retired at its first check.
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
          AND EXISTS (SELECT 1 FROM head_consumption hc WHERE hc.package_id = pp.package_id)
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

-- The admin's list of unindexed artifacts (ADR 0037) leaves out a package some repository
-- states a copy for: its code is that repository's, and is never indexed from its jar. A
-- package that only has an alias stays on the list, since indexing that build from its jar
-- is how it gets exact answers.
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
   AND NOT EXISTS (SELECT 1 FROM package_copy cp WHERE cp.name_a = p.name)
 GROUP BY p.id, p.name, p.version;
