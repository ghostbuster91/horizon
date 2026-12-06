-- ADR 0036: a snapshot's build's resolved dependencies, as `horizon upload` sends them.
--
-- `package_consumed_by` says which packages a snapshot's code references. This says which
-- packages its build resolved: transitive and runtime-only ones included, which is what
-- "which repositories use library X at version Y" has to be answered from. The two are
-- kept apart. Nothing here feeds release GC or the onboarding queue.
--
-- `has_dependency_list` keeps "no list" apart from "an empty list". Every row that
-- existed before has none, and neither does any upload that did not send one (an older
-- CLI, an upload that bypassed it). A query over dependencies reports such a snapshot's
-- repository as unknown, never as unaffected.
--
-- `scope` is where the build put the dependency, in Maven's words, as the build tool said:
-- scip-java's sbt plugin writes it (`*.dependency-scopes.txt`); its `*dependencies.txt`,
-- all Maven and Gradle have, does not, and the scope is then null. Null is not "test":
-- nothing says the package is not shipped. A text CHECK, not an enum type (ADR 0006),
-- matching `horizon.db.DependencyScope`.
ALTER TABLE index_upload ADD COLUMN has_dependency_list boolean NOT NULL DEFAULT false;

ALTER TABLE snapshot ADD COLUMN has_dependency_list boolean NOT NULL DEFAULT false;

-- The list as `createIndexUpload` received it, until the worker has made it the snapshot's.
-- Names and versions rather than `package` ids, so that an upload that is never finished
-- creates no `package` rows. Written in the transaction that creates the upload, so a list
-- is there whole or not at all. `SnapshotGc` drops it once the upload's job is finished
-- or the upload is abandoned.
CREATE TABLE index_upload_dependency (
    upload_id uuid NOT NULL REFERENCES index_upload ON DELETE CASCADE,
    name      text NOT NULL CHECK (name <> '.' AND name <> ''),
    version   text NOT NULL CHECK (version <> '.' AND version <> ''),
    scope     text CHECK (scope IN ('compile', 'runtime', 'provided', 'test')),
    PRIMARY KEY (upload_id, name, version)
);

CREATE TABLE snapshot_dependency (
    snapshot_id bigint NOT NULL REFERENCES snapshot ON DELETE CASCADE,
    package_id  bigint NOT NULL REFERENCES package,
    scope       text CHECK (scope IN ('compile', 'runtime', 'provided', 'test')),
    PRIMARY KEY (snapshot_id, package_id)
);

-- "Which snapshots depend on this package" reads the pair backwards.
CREATE INDEX snapshot_dependency_by_package ON snapshot_dependency (package_id);
