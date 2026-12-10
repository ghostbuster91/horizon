-- ADR 0051: a package's aliases are found by its name, through the indexes.
--
-- Every query that follows an alias starts from a symbol and asks for the aliases of that
-- symbol's package. V21 and V23 wrote the answer as plain joins over `package_alias`, and
-- Postgres could not use them that way. `package_alias` is a `UNION ALL` of joins, and a
-- join clause is not pushed into such a subquery, so "the aliases of this name" was
-- computed by reading every alias in force and keeping the rows for the name. Measured
-- on a synthetic model registry of ten thousand pairs, that was half a second for one
-- symbol's names. The implementations walk asks once for every key it reaches, inside
-- its recursive statement, and a type with three thousand implementors did not answer
-- in five minutes.
--
-- What changes is how the three views are written, not what they contain:
--
-- 1. `symbol_twin` asks for a package's aliases in a `LATERAL` subquery. The package name
--    is then a value the subquery is planned with, and it reaches the indexes over
--    `snapshot_package_alias (name_a)`, `(name_b)` and `package_copy`'s two.
-- 2. Whether a row counts is checked for that row, starting from the names it holds. As
--    joins, the planner was free to start from the snapshots instead, and it costs a
--    snapshot by the average one, which provides one package. The snapshots that hold
--    aliases are a registry's, which provide hundreds.
--
-- `OFFSET 0` is what keeps a check a filter on the row above it: Postgres turns a plain
-- `EXISTS` into a join it may reorder, and leaves one with an `OFFSET` alone. Removing one
-- changes no answer and brings the slow plans back.

-- V21's view, with the check written from the carried name: its packages, the snapshots
-- that provide one, and among those one of the repository's that resolution reads.
CREATE OR REPLACE VIEW package_copy_in_force AS
SELECT c.repo_id, c.name_a, c.version_a, c.name_b, c.version_b
  FROM package_copy c
 WHERE EXISTS (
       SELECT 1
         FROM package p
        WHERE p.name = c.name_b
          AND EXISTS (
              SELECT 1
                FROM package_provided_by pp
                JOIN resolvable_snapshot rs ON rs.id = pp.snapshot_id
               WHERE pp.package_id = p.id
                 AND rs.repo_id = c.repo_id
              OFFSET 0
          )
       OFFSET 0
   );

-- V21's view, with the check written from the pair's two names: their packages, and
-- whether the snapshot that holds the pair provides one and is one resolution reads.
-- `package_provided_by`'s key is the package and the snapshot, so that is one probe for
-- each version of the two names.
CREATE OR REPLACE VIEW package_alias AS
WITH held AS NOT MATERIALIZED (
    SELECT a.name_a, a.name_b
      FROM snapshot_package_alias a
     WHERE EXISTS (
           SELECT 1
             FROM package p
            WHERE p.name IN (a.name_a, a.name_b)
              AND EXISTS (
                  SELECT 1
                    FROM package_provided_by pp
                    JOIN resolvable_snapshot rs ON rs.id = pp.snapshot_id
                   WHERE pp.package_id = p.id
                     AND pp.snapshot_id = a.snapshot_id
                  OFFSET 0
              )
           OFFSET 0
       )
    UNION ALL
    SELECT c.name_a, c.name_b FROM package_copy_in_force c
)
SELECT name_a AS name, name_b AS alias FROM held
UNION ALL
SELECT name_b AS name, name_a AS alias FROM held;

-- V23's view, with the aliases of the symbol's package asked for by name. A pair held by
-- several snapshots is one alias here, so a twin is looked up once for it; a symbol's
-- versions still share a key, so whoever reads this asks for distinct keys.
--
-- Read it for a key, or for a few. Each row of `symbol` it starts from asks for its
-- package's aliases again, so a statement with many keys of few packages asks for the
-- aliases of those packages itself, once each (`SymbolNames`).
CREATE OR REPLACE VIEW symbol_twin AS
SELECT sym.symbol_key AS key, twin.symbol_key AS twin_key
  FROM symbol sym
 CROSS JOIN LATERAL (
       SELECT DISTINCT a.alias
         FROM package_alias a
        WHERE a.name = sym.pkg_name
     ) names
  JOIN symbol twin ON twin.name_key = sym.name_key AND twin.pkg_name = names.alias
 WHERE NOT sym.is_sentinel_package
   AND NOT twin.is_sentinel_package;
