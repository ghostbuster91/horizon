package horizon.db

import Jdbc.*

/** The constraints that stand between Horizon and *confidently wrong* navigation.
  *
  * Every case here is a thing that, left unenforced, produces an answer rather than an
  * error: a second row for one repository, two snapshots for one commit, a sentinel symbol
  * shared between unrelated services. Those are the failures spec §7 says are worse than
  * a missing link.
  */
class SchemaInvariantsTest extends munit.FunSuite:

  private val database = TestPostgres.migrated("invariants")

  private def withRows[A](use: Rows => A): A =
    database.withConnection(connection => use(Rows(connection)))

  test("a GHE repository cannot become two rows through casing"):
    // repo.id is hashed into every sentinel-package symbol (spec §2, §7 requirement 1), so
    // a duplicate repo row splits one repository's symbols across two identities and
    // breaks navigation *within* it.
    withRows: rows =>
      val _ = rows.repo("Acme", "Widgets")
      assertEquals(SqlState.violationOf(rows.repo("acme", "widgets")), SqlState.UniqueViolation)

  test("one commit of one repo indexed by one tool is one snapshot"):
    // §4 item 5: CI retries, and a re-upload must replace rather than accumulate.
    withRows: rows =>
      val repo = rows.repo("acme", "idempotent")
      val _    = rows.snapshot(repo, commitSha = Rows.sha(11))
      assertEquals(
        SqlState.violationOf(rows.snapshot(repo, commitSha = Rows.sha(11))),
        SqlState.UniqueViolation
      )

  test("the same commit indexed by a different tool is a different snapshot"):
    // The uniqueness key includes tool_name because scip-java and a future scip-go would
    // each produce a legitimate index of the same commit.
    withRows: rows =>
      val repo = rows.repo("acme", "two-tools")
      val _    = rows.snapshot(repo, commitSha = Rows.sha(12), toolName = "scip-java")
      val other = rows.snapshot(repo, commitSha = Rows.sha(12), toolName = "scip-go")
      assert(other > 0)

  test("a commit sha must be a full sha, not an abbreviation or a ref"):
    // An abbreviation would slip past the idempotency key above and create a second
    // snapshot for a commit we already have.
    withRows: rows =>
      val repo = rows.repo("acme", "shas")
      assertEquals(SqlState.violationOf(rows.snapshot(repo, commitSha = "a1b2c3d")), SqlState.CheckViolation)
      assertEquals(SqlState.violationOf(rows.snapshot(repo, commitSha = "refs/heads/main")), SqlState.CheckViolation)
      // Uppercase hex is the same commit spelled differently, and would slip past the
      // idempotency key just as an abbreviation would. Git writes lowercase.
      assertEquals(SqlState.violationOf(rows.snapshot(repo, commitSha = "A1" * 20)), SqlState.CheckViolation)
      // SHA-1 and SHA-256 repositories are both acceptable.
      assert(rows.snapshot(repo, commitSha = "b" * 40) > 0)
      assert(rows.snapshot(repo, commitSha = "c" * 64, ref = "refs/heads/other") > 0)

  test("a path appears once per snapshot"):
    withRows: rows =>
      val snapshot = rows.snapshot(rows.repo("acme", "paths"))
      val _        = rows.document(snapshot, "src/main/java/A.java")
      assertEquals(
        SqlState.violationOf(rows.document(snapshot, "src/main/java/A.java")),
        SqlState.UniqueViolation
      )

  test("symbol digests must be the 128 bits the symbol layer produces"):
    // The width is chosen for the birthday bound (spec §2): a collision is navigation into
    // the wrong definition. A truncated digest would quietly raise that risk.
    database.withConnection: connection =>
      assertEquals(
        SqlState.violationOf(
          connection.exec(
            """INSERT INTO symbol
                 (symbol_hash, symbol_key, symbol_text, pkg_name, pkg_version, descriptors, is_sentinel_package)
               VALUES (?, ?, 'x', 'jdk', '21', 'java/lang/String#', false)""",
            Array[Byte](1, 2, 3, 4, 5, 6, 7, 8),
            Array.fill[Byte](16)(0)
          )
        ),
        SqlState.CheckViolation
      )

  test("two leaf repos keep their identical sentinel symbols apart (spec §8.2)"):
    // The correctness invariant of §7 requirement 1, at the storage layer: both repos
    // emit byte-identical symbol *text*, and the rows must still be distinct, because the
    // hash is repo-scoped. Getting this wrong sends a user into another team's service.
    withRows: rows =>
      val sentinel = "scip-java maven . . minimized/Methods#"
      val left     = rows.repo("acme", "service-a")
      val right    = rows.repo("acme", "service-b")
      val leftId   = rows.symbol(sentinel, left)
      val rightId  = rows.symbol(sentinel, right)
      assertNotEquals(leftId, rightId)

      val (texts, hashes) = database.withConnection: connection =>
        val rowsFound = connection.query(
          "SELECT symbol_text, encode(symbol_hash, 'hex') FROM symbol WHERE id IN (?, ?)",
          leftId,
          rightId
        )(r => (r.getString(1), r.getString(2)))
        (rowsFound.map(_._1).distinct, rowsFound.map(_._2).distinct)
      assertEquals(texts, Vector(sentinel), "the two repos do not emit the same text")
      assertEquals(hashes.size, 2, "the sentinel symbols collapsed into one identity")

  test("a shared library symbol is one identity whatever repo refers to it"):
    // The other half of the same decision (spec §8.1): a non-sentinel symbol must *not* be
    // repo-scoped, or the cross-repo join never happens at all.
    withRows: rows =>
      val guava = "scip-java maven maven/com.google.guava/guava 31.1-jre com/google/common/collect/ImmutableList#"
      val consumerA = rows.repo("acme", "consumer-a")
      val consumerB = rows.repo("acme", "consumer-b")
      val interned  = rows.symbol(guava, consumerA)
      // The second repo interning the same symbol collides on symbol_hash, which is
      // exactly how ingest's batched upsert dedupes it into one row.
      assertEquals(SqlState.violationOf(rows.symbol(guava, consumerB)), SqlState.UniqueViolation)
      assert(interned > 0)

  test("the unknown-package sentinel is not a package"):
    // §7 requirement 2: it would otherwise head the onboarding queue forever, and nobody
    // can onboard `.`.
    withRows: rows =>
      assertEquals(SqlState.violationOf(rows.pkg(".", ".")), SqlState.CheckViolation)
      assertEquals(SqlState.violationOf(rows.pkg("maven/com.example/lib", ".")), SqlState.CheckViolation)

  test("a posting with no references is meaningless"):
    withRows: rows =>
      val repo     = rows.repo("acme", "refcount")
      val snapshot = rows.snapshot(repo)
      val document = rows.document(snapshot, "A.java")
      val symbol   = rows.symbol("scip-java maven jdk 21 java/lang/String#", repo)
      assertEquals(
        SqlState.violationOf(rows.posting(symbol, document, snapshot, repo, refCount = 0)),
        SqlState.CheckViolation
      )

  test("relationship flags stay within the four bits that exist"):
    withRows: rows =>
      val repo     = rows.repo("acme", "flags")
      val snapshot = rows.snapshot(repo)
      val parent   = rows.symbol("scip-java maven . . minimized/Overrides#", repo)
      val child    = rows.symbol("scip-java maven . . minimized/Overrides#Child#", repo)
      rows.relationship(snapshot, child, parent, flags = 2)
      assertEquals(
        SqlState.violationOf(rows.relationship(snapshot, parent, child, flags = 16)),
        SqlState.CheckViolation
      )

  test("dropping a snapshot drops everything it owns and nothing it shares"):
    // Retention (§3) is a DELETE on `snapshot`. If any of these did not cascade, GC would
    // leave rows pointing at a snapshot that no longer exists; if `symbol` cascaded, a
    // reference from another repository would lose its target for no reason.
    withRows: rows =>
      val repo     = rows.repo("acme", "cascade")
      val snapshot = rows.snapshot(repo, commitSha = Rows.sha(21))
      val document = rows.document(snapshot, "A.java")
      val defined  = rows.symbol("scip-java maven . . cascade/A#", repo)
      val referred = rows.symbol("scip-java maven jdk 21 java/lang/Integer#", repo)
      rows.definition(defined, snapshot, document)
      rows.posting(defined, document, snapshot, repo, hasDefinition = true)
      rows.posting(referred, document, snapshot, repo, refCount = 3)
      rows.relationship(snapshot, defined, referred)
      val library = rows.pkg("maven/com.example/cascade", "1.0.0")
      rows.provides(library, snapshot)
      rows.consumes(library, snapshot)

      database.withConnection: connection =>
        val _ = connection.exec("INSERT INTO snapshot_warning (snapshot_id, kind, detail) VALUES (?, 'blob_sha_mismatch', 'dirty tree')", snapshot)
        val _ = connection.exec("DELETE FROM snapshot WHERE id = ?", snapshot)

        def remaining(table: String, column: String = "snapshot_id"): Long =
          connection.count(s"SELECT count(*) FROM $table WHERE $column = ?", snapshot)

        assertEquals(remaining("document"), 0L)
        assertEquals(remaining("definition"), 0L)
        assertEquals(remaining("symbol_document"), 0L)
        assertEquals(remaining("symbol_relationship"), 0L)
        assertEquals(remaining("package_provided_by"), 0L)
        assertEquals(remaining("package_consumed_by"), 0L)
        assertEquals(remaining("snapshot_warning"), 0L)
        // The shared vocabulary survives: another repo's reference to Integer# still
        // resolves, and `package` itself is not snapshot-owned.
        assertEquals(connection.count("SELECT count(*) FROM symbol WHERE id IN (?, ?)", defined, referred), 2L)
        assertEquals(connection.count("SELECT count(*) FROM package WHERE id = ?", library), 1L)

  test("a repository's postings live in exactly one partition"):
    // What makes GC partition-local. Routing by hash means we cannot predict *which*
    // partition a repo lands in, but "all of one repo in one place, and the estate spread
    // over several" is the property the design actually rests on.
    withRows: rows =>
      val placements = (1 to 12).map: n =>
        val repo     = rows.repo("spread", s"repo-$n")
        val snapshot = rows.snapshot(repo, commitSha = Rows.sha(100 + n))
        val document = rows.document(snapshot, "A.java")
        val symbol   = rows.symbol(s"scip-java maven . . spread$n/A#", repo)
        rows.posting(symbol, document, snapshot, repo)
        rows.posting(symbol, rows.document(snapshot, "B.java"), snapshot, repo)
        val partitions = database.withConnection:
          _.query(
            "SELECT DISTINCT tableoid::regclass::text FROM symbol_document WHERE repo_id = ?",
            repo
          )(_.getString(1))
        assertEquals(partitions.size, 1, s"repo $n is split across $partitions")
        partitions.head
      assert(
        placements.distinct.sizeIs > 1,
        s"12 repositories all hashed into ${placements.distinct}"
      )
