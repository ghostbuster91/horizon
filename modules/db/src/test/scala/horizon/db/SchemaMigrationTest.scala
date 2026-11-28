package horizon.db

import Jdbc.*

/** That the migrations apply, and that what they leave behind is the schema spec §3
  * describes.
  *
  * The shape assertions are not ceremony: a missing index here is not a failing query but
  * a sequential scan over the largest table in the system, and a missing partition is a
  * GC that takes a table lock. Neither shows up in a test that only inserts and selects.
  */
class SchemaMigrationTest extends munit.FunSuite:

  test("every migration applies to an empty database"):
    val database = TestPostgres.create("migration")
    val summary  = Migrations.run(database.jdbcUrl, database.user, database.password)
    assertEquals(summary.applied, 1)
    assertEquals(summary.schemaVersion, Some("1"))

  test("migrating an already-migrated database does nothing"):
    // The api and worker roles are one binary (spec §4) and both will run this on
    // startup, so a second run has to be a no-op rather than an error — and must still
    // report where the schema stands, which is the point of reading the version back from
    // `info` rather than from the migration result.
    val database = TestPostgres.create("migration_idempotent")
    val first    = Migrations.run(database.jdbcUrl, database.user, database.password)
    val second   = Migrations.run(database.jdbcUrl, database.user, database.password)
    assertEquals(first.applied, 1)
    assertEquals(second.applied, 0)
    assertEquals(second.schemaVersion, Some("1"))

  test("a migration can be driven from an existing DataSource"):
    // The overload the api and worker will actually use, once they own a pool.
    val database = TestPostgres.create("migration_datasource")
    assertEquals(Migrations.run(database.dataSource).applied, 1)
    assertEquals(Migrations.run(database.dataSource).applied, 0)

  private val database = TestPostgres.migrated("schema")

  test("the tables spec §3 names all exist"):
    val tables = database.withConnection:
      _.query(
        """SELECT table_name FROM information_schema.tables
            WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
              AND table_name NOT LIKE 'symbol_document_p%'
              AND table_name <> 'flyway_schema_history'
            ORDER BY table_name"""
      )(_.getString(1))
    assertEquals(
      tables,
      Vector(
        "definition",
        "document",
        "index_upload",
        "ingest_job",
        "package",
        "package_consumed_by",
        "package_provided_by",
        "repo",
        "snapshot",
        "snapshot_warning",
        "symbol",
        "symbol_document",
        "symbol_relationship"
      )
    )

  test("both retention rules exist as views"):
    val views = database.withConnection:
      _.query(
        "SELECT table_name FROM information_schema.views WHERE table_schema = 'public' ORDER BY table_name"
      )(_.getString(1))
    assertEquals(views, Vector("droppable_release_snapshot", "unprovided_package"))

  test("symbol_document is hash-partitioned by repo_id into 16 partitions"):
    // §3: so that snapshot GC is a partition-local delete rather than a table-wide vacuum
    // storm. The modulus is physical layout — changing it later means moving rows — so it
    // is worth pinning.
    val strategy = database.withConnection:
      _.queryOne(
        """SELECT pt.partstrat, string_agg(a.attname, ',') AS columns
             FROM pg_partitioned_table pt
             JOIN pg_class c ON c.oid = pt.partrelid
             JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum = ANY (pt.partattrs)
            WHERE c.relname = 'symbol_document'
            GROUP BY pt.partstrat"""
      )(r => (r.getString(1), r.getString(2)))
    assertEquals(strategy, ("h", "repo_id"))

    val partitions = database.withConnection:
      _.count(
        """SELECT count(*) FROM pg_class c
             JOIN pg_inherits i ON i.inhrelid = c.oid
             JOIN pg_class parent ON parent.oid = i.inhparent
            WHERE parent.relname = 'symbol_document'"""
      )
    assertEquals(partitions, 16L)

  test("the indexes spec §3 calls load-bearing exist"):
    val indexes = database.withConnection:
      _.query("SELECT indexname FROM pg_indexes WHERE schemaname = 'public'")(_.getString(1)).toSet
    val required = Set(
      "symbol_document_by_key",     // cross-repo "who references this symbol"
      "symbol_document_by_document",// the references panel, grouped by file
      "definition_by_symbol",       // §2 step 3, the hot path
      "symbol_by_key",              // version-stripped aggregation
      "symbol_display_name_trgm",   // searchSymbols
      "repo_ghe_identity",          // one row per GHE repository, case-insensitively
      "snapshot_ready_ref",         // Repository.snapshot(revision)
      "ingest_job_queue"            // the SKIP LOCKED claim
    )
    assertEquals(required.diff(indexes), Set.empty[String])

  test("the display-name index is a trigram index, not a btree"):
    // A btree on display_name would answer prefix queries and silently fail the infix
    // ones searchSymbols is for.
    val definition = database.withConnection:
      _.queryOne("SELECT indexdef FROM pg_indexes WHERE indexname = 'symbol_display_name_trgm'")(_.getString(1))
    assert(definition.contains("gin"), definition)
    assert(definition.contains("gin_trgm_ops"), definition)

  test("the partitioned table's indexes reach every partition"):
    // An index created on the parent is only useful if Postgres propagated it; a query
    // against one repository must not fall back to a sequential scan of its partition.
    val perPartition = database.withConnection:
      _.count(
        """SELECT count(*) FROM pg_indexes
            WHERE schemaname = 'public' AND tablename LIKE 'symbol_document_p%'
              AND indexdef LIKE '%symbol_key%'"""
      )
    assertEquals(perPartition, 16L)
