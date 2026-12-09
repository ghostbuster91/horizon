package horizon.db

import weaver.{Expectations, SimpleIOSuite}

import Jdbc.*

/** That the migrations apply, and that what they leave behind is the schema spec §3
  * describes.
  *
  * The shape assertions are not ceremony: a missing index here is not a failing query but
  * a sequential scan over the largest table in the system, and a missing partition is a
  * GC that takes a table lock. Neither shows up in a test that only inserts and selects.
  */
object SchemaMigrationSuite extends SimpleIOSuite {

  pureTest("every migration applies to an empty database") {
    val database = TestPostgres.create("migration")
    val summary  = Migrations.run(database.jdbcUrl, database.user, database.password)
    expect.same(23, summary.applied) and
      expect.same(Some("23"), summary.schemaVersion)
  }

  pureTest("migrating an already-migrated database does nothing") {
    // The api and worker roles are one binary (spec §4) and both will run this on
    // startup, so a second run has to be a no-op rather than an error — and must still
    // report where the schema stands, which is the point of reading the version back from
    // `info` rather than from the migration result.
    val database = TestPostgres.create("migration_idempotent")
    val first    = Migrations.run(database.jdbcUrl, database.user, database.password)
    val second   = Migrations.run(database.jdbcUrl, database.user, database.password)
    expect.same(23, first.applied) and
      expect.same(0, second.applied) and
      expect.same(Some("23"), second.schemaVersion)
  }

  pureTest("a migration can be driven from an existing DataSource") {
    // The overload the api and worker will actually use, once they own a pool.
    val database = TestPostgres.create("migration_datasource")
    val first    = expect.same(23, Migrations.run(database.dataSource).applied)
    val second   = expect.same(0, Migrations.run(database.dataSource).applied)
    first and second
  }

  private val database = TestPostgres.migrated("schema")

  pureTest("the tables spec §3 names all exist") {
    val tables = database.withConnection {
      _.query(
        """SELECT table_name FROM information_schema.tables
            WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
              AND table_name NOT LIKE 'symbol_document_p%'
              AND table_name <> 'flyway_schema_history'
            ORDER BY table_name"""
      )(_.getString(1))
    }
    expect.same(
      Vector(
        "app_user",
        "artifact_approval",
        "artifact_index_job",
        "definition",
        "document",
        "index_upload",
        "index_upload_alias",
        "index_upload_dependency",
        "index_upload_tool",
        "ingest_job",
        "oauth_attempt",
        "package",
        "package_consumed_by",
        "package_copy",
        "package_provided_by",
        "rejected_range",
        "repo",
        "session",
        "session_cipher_key",
        "snapshot",
        "snapshot_dependency",
        "snapshot_package_alias",
        "snapshot_tool",
        "snapshot_warning",
        "source_text",
        "source_text_search",
        "symbol",
        "symbol_document",
        "symbol_relationship",
        "upload_token",
        "upload_token_repo"
      ),
      tables
    )
  }

  pureTest("the retention rules and what they read through exist as views") {
    val views = database.withConnection {
      _.query(
        "SELECT table_name FROM information_schema.views WHERE table_schema = 'public' ORDER BY table_name"
      )(_.getString(1))
    }
    expect.same(
      Vector(
        "droppable_release_snapshot",
        "head_consumption",
        "package_alias",
        "package_copy_in_force",
        "resolvable_snapshot",
        "symbol_twin",
        "unprovided_package"
      ),
      views
    )
  }

  pureTest("symbol_document is hash-partitioned by repo_id into 16 partitions") {
    // §3: so that snapshot GC is a partition-local delete rather than a table-wide vacuum
    // storm. The modulus is physical layout — changing it later means moving rows — so it
    // is worth pinning.
    val strategy = database.withConnection {
      _.queryOne(
        """SELECT pt.partstrat, string_agg(a.attname, ',') AS columns
             FROM pg_partitioned_table pt
             JOIN pg_class c ON c.oid = pt.partrelid
             JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum = ANY (pt.partattrs)
            WHERE c.relname = 'symbol_document'
            GROUP BY pt.partstrat"""
      )(r => (r.getString(1), r.getString(2)))
    }
    val partitions = database.withConnection {
      _.count(
        """SELECT count(*) FROM pg_class c
             JOIN pg_inherits i ON i.inhrelid = c.oid
             JOIN pg_class parent ON parent.oid = i.inhparent
            WHERE parent.relname = 'symbol_document'"""
      )
    }
    expect.same(("h", "repo_id"), strategy) and
      expect.same(16L, partitions)
  }

  pureTest("the indexes spec §3 calls load-bearing exist") {
    val indexes = database.withConnection {
      _.query("SELECT indexname FROM pg_indexes WHERE schemaname = 'public'")(_.getString(1)).toSet
    }
    val required = Set(
      "symbol_document_by_key",      // cross-repo "who references this symbol"
      "symbol_document_by_document", // the references panel, grouped by file
      "definition_by_symbol",        // §2 step 3, the hot path
      "symbol_by_key",               // version-stripped aggregation
      "symbol_display_name_trgm",    // searchSymbols
      "repo_ghe_identity",           // one row per GHE repository, case-insensitively
      "snapshot_ready_ref",          // Repository.snapshot(revision)
      "ingest_job_queue",            // the SKIP LOCKED claim
      "ingest_job_by_snapshot",      // snapshot GC's ON DELETE SET NULL
      "ingest_job_reaping",          // the reaper's stuck-running scan
      "symbol_relationship_by_from", // "what does this symbol reference"
      "session_by_expiry",           // a future expired-session reaper
      "source_text_search_trgm"      // cross-repo searchText candidate index
    )
    expect.same(Set.empty[String], required.diff(indexes))
  }

  pureTest("the display-name and source-text-search indexes are trigram GIN indexes") {
    // A btree on display_name would answer prefix queries and silently fail the infix
    // ones searchSymbols is for; source_text_search_trgm accelerates searchText.
    val displayDef = database.withConnection {
      _.queryOne("SELECT indexdef FROM pg_indexes WHERE indexname = 'symbol_display_name_trgm'")(
        _.getString(1)
      )
    }
    val searchDef = database.withConnection {
      _.queryOne("SELECT indexdef FROM pg_indexes WHERE indexname = 'source_text_search_trgm'")(
        _.getString(1)
      )
    }
    expect(displayDef.contains("gin")) and
      expect(displayDef.contains("gin_trgm_ops")) and
      expect(searchDef.contains("gin")) and
      expect(searchDef.contains("gin_trgm_ops"))
  }

  pureTest("the partitioned table's indexes reach every partition") {
    // An index created on the parent is only useful if Postgres propagated it; a query
    // against one repository must not fall back to a sequential scan of its partition.
    val perPartition = database.withConnection {
      _.count(
        """SELECT count(*) FROM pg_indexes
            WHERE schemaname = 'public' AND tablename LIKE 'symbol_document_p%'
              AND indexdef LIKE '%symbol_key%'"""
      )
    }
    expect.same(16L, perPartition)
  }
}
