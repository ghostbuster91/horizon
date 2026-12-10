-- ADR 0051: an alias pair is stored smaller name first, and "smaller" is by the names'
-- bytes, not by the database's collation.
--
-- V21 wrote the check as `name_a < name_b`, which Postgres evaluates under the database's
-- collation, while ingest orders the pair itself before it writes it. In a database
-- created with `C` the two agree. In one created with a language's collation (RDS's
-- default is `en_US.UTF-8`) they do not: there punctuation is ignored at the first level,
-- so `cont-management-svc` sorts after `content-activity-cdc` (`m` after `e`), ingest wrote
-- them the other way round (`-` before `e`), and the row was refused.
--
-- `"C"` compares the bytes of the encoded text, which a writer can compute for itself
-- (`PackageAlias.ordered`) and which no database's settings change. Only this check reads
-- the order: the keys and indexes over these columns are used for equality, and the
-- `package_alias` view reads every pair both ways round.

ALTER TABLE snapshot_package_alias DROP CONSTRAINT snapshot_package_alias_check;

-- A row the old check let in is in the database's order, which need not be the bytes'.
-- The old check also kept a pair from being held both ways round, so turning one cannot
-- meet its own mirror in the primary key.
UPDATE snapshot_package_alias
   SET name_a = name_b, name_b = name_a
 WHERE name_a COLLATE "C" > name_b COLLATE "C";

ALTER TABLE snapshot_package_alias
    ADD CONSTRAINT snapshot_package_alias_byte_order
    CHECK (name_a COLLATE "C" < name_b COLLATE "C");
