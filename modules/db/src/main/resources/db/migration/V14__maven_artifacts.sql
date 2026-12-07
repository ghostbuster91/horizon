-- ADR 0037: a library from a Maven repository, indexed from what it published.
--
-- Such a library is a `repo` row GHE knows nothing about. Its `ghe_org` is `maven:` and
-- the group id, its `ghe_name` the artifact id, so `maven:com.google.guava/guava`. A GHE
-- owner cannot contain a colon, so no GHE repository can take such a name and no upload
-- that GHE vouches for can land on such a row. Each version is a `release` snapshot of it.
-- The row is `internal`, has no default branch and no GHE id, and the CHECK below keeps the
-- last of those true whatever a later handshake tries.
ALTER TABLE repo
    ADD CONSTRAINT repo_maven_has_no_ghe_id
        CHECK (ghe_repo_id IS NULL OR lower(ghe_org) NOT LIKE 'maven:%');

-- What an upload token is for. `repositories` is every token so far: bound to an explicit
-- set of repositories (`upload_token_repo`). `artifacts` is an artifact indexer's: bound
-- to no repository, it claims `artifact_index_job` rows and uploads what each one names,
-- and nothing else. Neither passes for the other.
ALTER TABLE upload_token
    ADD COLUMN scope text NOT NULL DEFAULT 'repositories'
        CHECK (scope IN ('repositories', 'artifacts'));

-- An admin's standing word that an artifact may be indexed from the Maven repositories the
-- indexer is given: every version indexed code uses now, and every version it moves to.
-- Not per version, or each dependency bump would wait for an admin.
--
-- The coordinates are as Maven spells them, which for a Scala library includes the binary
-- suffix (`cats-core_3`): that is the artifact id its package name carries.
CREATE TABLE artifact_approval (
    group_id    text        NOT NULL CHECK (group_id <> ''),
    artifact_id text        NOT NULL CHECK (artifact_id <> ''),
    -- The GHE login of the admin who approved it.
    approved_by text        NOT NULL,
    approved_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (group_id, artifact_id)
);

-- One version of an approved artifact, on its way to being indexed. Keyed by the `package`
-- row that names it (`maven/<group>/<artifact>`, version), which is what indexed code's
-- symbols carry and what `package_provided_by` will say once its snapshot is ready.
--
--   queued       waiting for an indexer
--   running      an indexer holds it until `lease_expires_at`; after that it is anyone's
--   uploaded     the indexer handed its index to the ingest queue (`upload_id`); whether
--                that became a snapshot is the ingest job's to say
--   failed       it could not be indexed, and `detail` says why; an admin may retry it
--   unsupported  nothing to index it from (no sources published, a language the indexer
--                does not read); retrying would find the same
--
-- A row is made for every unprovided version of an approved artifact when an indexer asks
-- for work, not when the approval is given, so a version indexed code moves to later
-- needs nobody's attention.
CREATE TABLE artifact_index_job (
    package_id       bigint      PRIMARY KEY REFERENCES package,
    status           text        NOT NULL
        CHECK (status IN ('queued', 'running', 'uploaded', 'failed', 'unsupported')),
    attempts         integer     NOT NULL DEFAULT 0,
    -- Names one claim. A second claim of the same job, after a lease ran out, gets another,
    -- so the indexer that lost it can no longer upload or report for it.
    claim_id         uuid,
    claimed_by       bigint      REFERENCES upload_token ON DELETE SET NULL,
    lease_expires_at timestamptz,
    upload_id        uuid        REFERENCES index_upload ON DELETE SET NULL,
    detail           text,
    next_attempt_at  timestamptz NOT NULL DEFAULT now(),
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    CHECK ((status = 'running') = (claim_id IS NOT NULL)),
    CHECK ((status = 'running') = (lease_expires_at IS NOT NULL))
);

CREATE UNIQUE INDEX artifact_index_job_claim ON artifact_index_job (claim_id)
    WHERE claim_id IS NOT NULL;

-- The claim's index: the oldest eligible job an indexer could take.
CREATE INDEX artifact_index_job_queue ON artifact_index_job (next_attempt_at, created_at)
    WHERE status IN ('queued', 'running');
