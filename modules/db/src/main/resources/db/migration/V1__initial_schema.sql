-- Horizon's initial schema: the symbol graph, the ingest control plane, and the two
-- retention rules expressed as views.
--
-- This is docs/spec.md §3's sketch turned into DDL. Where it deviates from the sketch the
-- comment says so and why; the sketch is explicitly "schema and API sketches rather than
-- final DDL", so the deviations are refinements, not disagreements.
--
-- Three conventions throughout:
--
--   * Enumerations are `text` with a CHECK, not Postgres enum types. The values are the
--     same strings the GraphQL layer speaks, and adding one is a one-line migration
--     rather than an ALTER TYPE that cannot run in the same transaction as its use.
--   * Identifiers are `bigint GENERATED ALWAYS AS IDENTITY`. Surrogate keys, because
--     repo.id in particular participates in the hash of sentinel-package symbols (§2, §7)
--     and must survive a GHE rename.
--   * Everything a snapshot owns cascades from `snapshot`, so GC is one DELETE. Symbols
--     are the exception: they are the shared vocabulary that outlives any one snapshot.

CREATE EXTENSION IF NOT EXISTS pg_trgm;


-- ---------------------------------------------------------------------------------------
-- Repositories and snapshots
-- ---------------------------------------------------------------------------------------

CREATE TABLE repo (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ghe_org         text        NOT NULL,
    ghe_name        text        NOT NULL,
    clone_url       text        NOT NULL,
    default_branch  text        NOT NULL,
    -- §5: `public` and `internal` short-circuit the per-user ACL check entirely.
    visibility      text        NOT NULL CHECK (visibility IN ('public', 'internal', 'private')),
    created_at      timestamptz NOT NULL DEFAULT now()
);

-- Case-insensitive, because GHE repository names are: `Acme/Thing` and `acme/thing` are
-- the same repository and must never become two rows. This is not cosmetic — a duplicate
-- repo row means two different repo_ids, and sentinel-package symbols are hashed with the
-- repo id (§2, §7 requirement 1), so the same `. .` symbol would hash two ways and
-- intra-repo navigation would break across snapshots of one repository.
CREATE UNIQUE INDEX repo_ghe_identity ON repo (lower(ghe_org), lower(ghe_name));

CREATE TABLE snapshot (
    id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    repo_id        bigint      NOT NULL REFERENCES repo ON DELETE CASCADE,
    -- Full lowercase hex, SHA-1 or SHA-256. Abbreviations are rejected deliberately: the
    -- idempotency key below is (repo, commit_sha, tool_name), and an abbreviated sha
    -- would create a second snapshot row for a commit we already have.
    commit_sha     text        NOT NULL CHECK (commit_sha ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    ref            text        NOT NULL,
    -- §3: the two storage profiles. `release` snapshots carry symbols, definitions and
    -- package_provided_by only — no postings, no occurrence blobs.
    kind           text        NOT NULL CHECK (kind IN ('branch_head', 'release')),
    tool_name      text        NOT NULL,
    tool_version   text        NOT NULL,
    -- `file:///abs/path` as the build machine reported it (notes §15). Kept so that a
    -- path normalization can be re-derived or audited after the fact.
    project_root   text        NOT NULL,
    -- §4: reads only ever see `ready`, which is what makes the visibility flip atomic.
    status         text        NOT NULL CHECK (status IN ('pending', 'ingesting', 'ready', 'superseded', 'failed')),
    -- §7: a classification signal (leaf versus publishing), not a health alarm. Null until
    -- ingest has counted; 1.0 for an all-sentinel leaf repo, which is a normal state.
    sentinel_ratio double precision CHECK (sentinel_ratio BETWEEN 0 AND 1),
    indexed_at     timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    -- §4 item 5: a CI retry re-uploading the same commit must replace, not duplicate.
    UNIQUE (repo_id, commit_sha, tool_name)
);

-- The revision lookup behind `Repository.snapshot(revision)` (§6), and the only shape a
-- read ever wants: this repo, this ref, visible.
CREATE INDEX snapshot_ready_ref ON snapshot (repo_id, ref) WHERE status = 'ready';

-- Retention (§3): "keep the latest ready snapshot per branch plus the last K" needs the
-- snapshots of one repo and kind, newest first.
CREATE INDEX snapshot_retention ON snapshot (repo_id, kind, indexed_at DESC);

-- §4: a blob-sha mismatch between index and git mirror is a warning, not a failure —
-- it usually means the index was built from a dirty tree and the data is still mostly
-- good. `kind` is intentionally unconstrained: a new warning should not need a migration,
-- and a warning we fail to recognise is still worth showing (§6 exposes them verbatim).
CREATE TABLE snapshot_warning (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    snapshot_id bigint      NOT NULL REFERENCES snapshot ON DELETE CASCADE,
    kind        text        NOT NULL,
    detail      text        NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX snapshot_warning_snapshot ON snapshot_warning (snapshot_id);

CREATE TABLE document (
    id                  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    snapshot_id         bigint NOT NULL REFERENCES snapshot ON DELETE CASCADE,
    -- Repo-relative, after normalizing Metadata.project_root (§4).
    relative_path       text   NOT NULL,
    -- A free-form string from the indexer ("java", "kotlin", "scala"), not an enum
    -- (notes §15).
    language            text,
    -- The git blob the mirror holds for this path at this commit. Null when the mirror had
    -- no such path — recorded as a snapshot warning rather than a failure (§4).
    git_blob_sha        text,
    line_count          integer CHECK (line_count >= 0),
    -- Tier 2 (§3). Null for a `release` snapshot, which has no occurrence blobs at all.
    occurrence_blob_uri text,
    UNIQUE (snapshot_id, relative_path)
);


-- ---------------------------------------------------------------------------------------
-- Symbols: the shared vocabulary
-- ---------------------------------------------------------------------------------------

-- One row per *identity*, which is not the same as one row per symbol string. For a
-- sentinel-package symbol the hash includes the repo id (§2, §7 requirement 1), so two
-- leaf repositories that both define `minimized/Methods#` get two rows with identical
-- symbol_text and different symbol_hash. That is the whole point: joining on the text
-- would send a user into another team's service.
--
-- Not owned by any snapshot, and so not deleted by snapshot GC: a symbol referenced from
-- repo A must survive the GC of the snapshot of B that defined it, or the reference
-- becomes unresolvable for no reason.
CREATE TABLE symbol (
    id                  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- 128-bit digests, exactly as horizon.scip.Digest128 writes them. The width is chosen
    -- for the birthday bound, not the table size: a collision here is navigation into the
    -- wrong definition, not a missing link.
    symbol_hash         bytea   NOT NULL CHECK (octet_length(symbol_hash) = 16),
    symbol_key          bytea   NOT NULL CHECK (octet_length(symbol_key) = 16),
    symbol_text         text    NOT NULL,
    pkg_name            text    NOT NULL,
    pkg_version         text    NOT NULL,
    descriptors         text    NOT NULL,
    -- Null until some snapshot *defines* the symbol. A reference carries the symbol string
    -- and nothing else — external_symbols is never populated (notes §2) — so a symbol
    -- interned from a reference has no metadata at all, and that is the normal state for
    -- anything we have not indexed the provider of.
    display_name        text,
    kind_num            integer,
    is_sentinel_package boolean NOT NULL,
    UNIQUE (symbol_hash)
);

-- §2: reference aggregation joins on the version-stripped key, and it is a range scan over
-- many rows rather than a point lookup.
CREATE INDEX symbol_by_key ON symbol (symbol_key);

-- §3: `searchSymbols` is a name lookup, and a trigram index is what makes an infix match
-- on a few million display names survivable.
CREATE INDEX symbol_display_name_trgm ON symbol USING gin (display_name gin_trgm_ops);

-- Precise, in Postgres, because there are few of them (§3).
--
-- Deviation from the sketch: the key includes document_id, so a symbol may have more than
-- one definition within a snapshot. Measured against a real index, no global symbol is
-- defined twice in one snapshot — but the sentinel package makes it *possible*, since one
-- aggregate run can cover several source sets that each define the same unqualified name.
-- Enforcing one row would then make ingest drop a definition, and a dropped definition is
-- invisible: the API would answer confidently with the wrong one of the two. Keeping both
-- lets `Symbol.definitions` (§6) say there are two, and resolution pick deterministically.
CREATE TABLE definition (
    symbol_id      bigint   NOT NULL REFERENCES symbol,
    snapshot_id    bigint   NOT NULL REFERENCES snapshot ON DELETE CASCADE,
    document_id    bigint   NOT NULL REFERENCES document ON DELETE CASCADE,
    -- 0-based lines, 0-based characters, end-exclusive (notes §6).
    sl             integer  NOT NULL CHECK (sl >= 0),
    sc             integer  NOT NULL CHECK (sc >= 0),
    el             integer  NOT NULL CHECK (el >= 0),
    ec             integer  NOT NULL CHECK (ec >= 0),
    -- The enclosing construct, when the indexer emitted one. All four coordinates are
    -- kept, where the sketch kept only the lines: the reader has the characters, they are
    -- two integers, and discarding them would make "show me the definition's extent"
    -- approximate for no saving worth measuring.
    enclosing_sl   integer,
    enclosing_sc   integer,
    enclosing_el   integer,
    enclosing_ec   integer,
    -- Snapshot-scoped rather than on `symbol`, unlike display_name and kind, because these
    -- are the bulky fields and they genuinely differ between versions of a library.
    documentation  text[]   NOT NULL DEFAULT '{}',
    signature_text text,
    PRIMARY KEY (snapshot_id, symbol_id, document_id)
);

-- §2 step 3: hash the symbol, hit `symbol`, follow to `definition`. This is the hot path.
CREATE INDEX definition_by_symbol ON definition (symbol_id);
CREATE INDEX definition_by_document ON definition (document_id);

-- Tier 1 (§3): one row per (symbol, document), not per occurrence. This is what answers
-- "which files reference this symbol, in which repos, how many times" without touching
-- object storage, and it is the table that would otherwise have tens of millions of rows
-- per large snapshot.
--
-- Partitioned by hash of repo_id so that dropping a repository's data is a partition-local
-- delete rather than a table-wide vacuum storm. The modulus is part of the physical layout:
-- changing it later means creating new partitions and moving rows, so 16 is a deliberate
-- middle — enough that no single partition holds the whole estate, few enough that a query
-- without a repo_id predicate does not plan over hundreds of relations.
CREATE TABLE symbol_document (
    symbol_id      bigint  NOT NULL REFERENCES symbol,
    -- Denormalized from `symbol` (§3) so the cross-repo "who references this library
    -- symbol" query is one index range scan with no join.
    symbol_key     bytea   NOT NULL CHECK (octet_length(symbol_key) = 16),
    document_id    bigint  NOT NULL REFERENCES document ON DELETE CASCADE,
    snapshot_id    bigint  NOT NULL REFERENCES snapshot ON DELETE CASCADE,
    repo_id        bigint  NOT NULL REFERENCES repo ON DELETE CASCADE,
    ref_count      integer NOT NULL CHECK (ref_count > 0),
    has_definition boolean NOT NULL,
    PRIMARY KEY (repo_id, symbol_id, document_id)
) PARTITION BY HASH (repo_id);

DO $$
BEGIN
    FOR remainder IN 0..15 LOOP
        EXECUTE format(
            'CREATE TABLE symbol_document_p%s PARTITION OF symbol_document '
            'FOR VALUES WITH (MODULUS 16, REMAINDER %s)',
            lpad(remainder::text, 2, '0'), remainder
        );
    END LOOP;
END
$$;

-- §3's named indexes. Created on the parent, so every partition gets one.
CREATE INDEX symbol_document_by_key ON symbol_document (symbol_key, repo_id);
CREATE INDEX symbol_document_by_document ON symbol_document (document_id);
CREATE INDEX symbol_document_by_snapshot ON symbol_document (snapshot_id);

-- notes §13: supertypes, overrides, and the aggregator's synthesized inverse edges, which
-- is what makes find-implementations a lookup rather than a traversal.
--
-- Deviation from the sketch: keyed by snapshot. Without it these edges would accumulate
-- for every commit ever indexed and nothing could ever remove them, and they would also
-- blend the hierarchies of different versions of the same library.
CREATE TABLE symbol_relationship (
    snapshot_id    bigint   NOT NULL REFERENCES snapshot ON DELETE CASCADE,
    from_symbol_id bigint   NOT NULL REFERENCES symbol,
    to_symbol_id   bigint   NOT NULL REFERENCES symbol,
    -- Bit 0 is_reference, bit 1 is_implementation, bit 2 is_type_definition,
    -- bit 3 is_definition. Packed rather than four columns because they are read as a set
    -- and never filtered on individually; not an enum, because they are not exclusive —
    -- an override is is_implementation *and* is_reference. Ingest ORs the flags if the
    -- same pair arrives twice in one snapshot.
    flags          smallint NOT NULL CHECK (flags BETWEEN 0 AND 15),
    PRIMARY KEY (snapshot_id, from_symbol_id, to_symbol_id)
);

-- "What implements this" reads the edge backwards.
CREATE INDEX symbol_relationship_by_target ON symbol_relationship (to_symbol_id);


-- ---------------------------------------------------------------------------------------
-- Packages: what we have, what we are missing
-- ---------------------------------------------------------------------------------------

-- No `manager` column: it is always literally `maven`, even for the JDK (notes §9). The
-- discriminator is the name — `jdk` versus `maven/<group>/<artifact>`.
--
-- The `. .` sentinel is rejected rather than stored. It is not a package, and letting it
-- in would put a row at the top of the onboarding queue below that nobody can ever act on
-- (§7 requirement 2). Ingest filters sentinel coordinates; this CHECK is what makes that a
-- guarantee rather than an intention.
CREATE TABLE package (
    id      bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name    text NOT NULL CHECK (name <> '.'),
    version text NOT NULL CHECK (version <> '.'),
    UNIQUE (name, version)
);

CREATE TABLE package_provided_by (
    package_id  bigint NOT NULL REFERENCES package,
    snapshot_id bigint NOT NULL REFERENCES snapshot ON DELETE CASCADE,
    PRIMARY KEY (package_id, snapshot_id)
);

CREATE TABLE package_consumed_by (
    package_id  bigint NOT NULL REFERENCES package,
    snapshot_id bigint NOT NULL REFERENCES snapshot ON DELETE CASCADE,
    PRIMARY KEY (package_id, snapshot_id)
);

CREATE INDEX package_provided_by_snapshot ON package_provided_by (snapshot_id);
CREATE INDEX package_consumed_by_snapshot ON package_consumed_by (snapshot_id);


-- ---------------------------------------------------------------------------------------
-- Ingest control plane (§4, §6)
-- ---------------------------------------------------------------------------------------

-- `createIndexUpload` writes one of these and hands back a presigned PUT; the hundreds of
-- megabytes never pass through GraphQL (§6). The id is a uuid rather than a sequence
-- because it travels to the client and back, and a guessable upload id would let one CI
-- job finalize another's upload.
CREATE TABLE index_upload (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    repo_id      bigint      NOT NULL REFERENCES repo ON DELETE CASCADE,
    commit_sha   text        NOT NULL CHECK (commit_sha ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    ref          text        NOT NULL,
    kind         text        NOT NULL CHECK (kind IN ('branch_head', 'release')),
    tool_name    text        NOT NULL,
    size_bytes   bigint      NOT NULL CHECK (size_bytes > 0),
    object_key   text        NOT NULL,
    state        text        NOT NULL CHECK (state IN ('awaiting_upload', 'finalized', 'abandoned')),
    created_at   timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz NOT NULL,
    finalized_at timestamptz
);

CREATE INDEX index_upload_expiry ON index_upload (expires_at) WHERE state = 'awaiting_upload';

-- The job queue is a table consumed with SELECT … FOR UPDATE SKIP LOCKED. No Kafka until
-- that demonstrably hurts (§4).
CREATE TABLE ingest_job (
    id                  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- One job per upload, so `finalizeIndexUpload` is idempotent under CI retries (§4).
    upload_id           uuid        NOT NULL UNIQUE REFERENCES index_upload ON DELETE CASCADE,
    -- Set once the worker has created the snapshot row. Survives the snapshot's GC as a
    -- null, because the job's own history is worth keeping after its data is dropped.
    snapshot_id         bigint      REFERENCES snapshot ON DELETE SET NULL,
    status              text        NOT NULL CHECK (status IN ('queued', 'running', 'ready', 'failed')),
    attempts            integer     NOT NULL DEFAULT 0,
    -- §6 polls progress rather than subscribing; a document count is the only progress
    -- figure ingest actually knows.
    documents_ingested  integer     NOT NULL DEFAULT 0,
    last_error          text,
    claimed_by          text,
    claimed_at          timestamptz,
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now()
);

-- The claim query's index: oldest queued job first, and nothing else in the index.
CREATE INDEX ingest_job_queue ON ingest_job (created_at) WHERE status = 'queued';


-- ---------------------------------------------------------------------------------------
-- The two rules that are easier to read as SQL than as prose
-- ---------------------------------------------------------------------------------------

-- §7 requirement 2: onboarding gaps derived from data, not from build config. Packages
-- that some ready snapshot depends on and no ready snapshot provides, ranked by how many
-- consumers are losing a link. Strictly better than auditing build files, because it only
-- ever names a repository whose absence is actually costing someone a link.
--
-- The JDK is excluded. It is unprovided by construction — we are never going to index it
-- as one of our repositories — and being consumed by everything it would otherwise sit
-- permanently at the top of a queue that exists to be acted on.
CREATE VIEW unprovided_package AS
SELECT p.id                                AS package_id,
       p.name,
       p.version,
       count(DISTINCT consumer.id)         AS consumer_snapshots,
       count(DISTINCT consumer.repo_id)    AS consumer_repos
  FROM package p
  JOIN package_consumed_by pc ON pc.package_id = p.id
  JOIN snapshot consumer     ON consumer.id = pc.snapshot_id AND consumer.status = 'ready'
 WHERE p.name <> 'jdk'
   AND NOT EXISTS (
       SELECT 1
         FROM package_provided_by pp
         JOIN snapshot provider ON provider.id = pp.snapshot_id AND provider.status = 'ready'
        WHERE pp.package_id = p.id
   )
 GROUP BY p.id, p.name, p.version;

-- §3: GC for releases is consumption-driven, not count-based. A release snapshot is
-- droppable exactly when no ready snapshot consumes any package version it provides —
-- "keep the last K releases" would break navigation for the one laggard service still
-- pinned to 1.0.4.
--
-- A release that provides nothing is droppable, which is correct: it cannot be the target
-- of a cross-repo resolution, so keeping it buys nothing.
CREATE VIEW droppable_release_snapshot AS
SELECT s.id AS snapshot_id,
       s.repo_id,
       s.commit_sha,
       s.ref
  FROM snapshot s
 WHERE s.kind = 'release'
   AND NOT EXISTS (
       SELECT 1
         FROM package_provided_by pp
         JOIN package_consumed_by pc ON pc.package_id = pp.package_id
         JOIN snapshot consumer     ON consumer.id = pc.snapshot_id AND consumer.status = 'ready'
        WHERE pp.snapshot_id = s.id
          AND consumer.id <> s.id
   );
