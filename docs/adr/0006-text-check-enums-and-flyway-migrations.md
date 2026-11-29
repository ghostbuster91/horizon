# 0006: `text` + `CHECK` enumerations and startup Flyway migrations

- **Status**: Accepted
- **Date**: 2026-11-26

## Context

PostgreSQL native `ENUM` types cannot be extended (`ALTER TYPE ... ADD VALUE`) and used within the same transaction, complicating migrations. Meanwhile, deploying `api` and `worker` binaries requires a reliable, idempotent way to apply schema migrations without manual DBA intervention on every boot.

## Decision

1. **Schema enumerations**: Represent all enumerated columns (`repo.visibility`, `snapshot.kind`, `snapshot.status`, `index_upload.state`, `ingest_job.status`) as `text` with explicit `CHECK (col IN (...))` constraints. Mirror each in `horizon.db.SchemaVocabulary` as a Scala 3 enum with `wireName`/`fromWireName`, wired through `horizon.db.Codecs`.
2. **Surrogate IDs**: Every surrogate ID is an opaque type `<: Long` or `<: UUID` in `horizon.db.Ids` (except `RepoId` in `horizon.scip`, which participates in sentinel symbol hashing). The upper bound is required so Skunk's `*:` match-type codec composition reduces.
3. **Startup provisioning**: Both `horizon.ingest.Main` and `horizon.api.Main` invoke `Migrations.run(config.db)` (Flyway, transactional locking via `flyway_schema_history`) before opening the Skunk session pool. `horizon.ingest.Main` additionally invokes `Buckets.provision(config.s3)` idempotently on startup.

## Consequences

- Adding an enum value touches three places together: a Flyway migration updating the `CHECK`, `SchemaVocabulary`, and `Codecs` (plus `SchemaMigrationSuite`/`SessionsSuite` version assertions).
- Both roles fail fast at startup if the database is unreachable or migrations cannot apply, rather than failing lazily on the first request or job.
- Concurrent replicas booting simultaneously serialize safely on Flyway's advisory/table lock and S3's idempotent bucket creation.
