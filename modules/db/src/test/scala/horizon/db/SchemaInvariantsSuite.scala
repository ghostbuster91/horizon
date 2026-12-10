package horizon.db

import weaver.{Expectations, SimpleIOSuite}

import Jdbc.*

/** The constraints that stand between Horizon and *confidently wrong* navigation.
  *
  * Every case here is a thing that, left unenforced, produces an answer rather than an
  * error: a second row for one repository, two snapshots for one commit, a sentinel symbol
  * shared between unrelated services. Those are the failures spec §7 says are worse than
  * a missing link.
  */
object SchemaInvariantsSuite extends SimpleIOSuite {

  private val database = TestPostgres.migrated("invariants")

  private def withRows[A](use: Rows => A): A =
    database.withConnection(connection => use(Rows(connection)))

  pureTest("a GHE repository cannot become two rows through casing") {
    // repo.id is hashed into every sentinel-package symbol (spec §2, §7 requirement 1), so
    // a duplicate repo row splits one repository's symbols across two identities and
    // breaks navigation *within* it.
    withRows { rows =>
      val _ = rows.repo("Acme", "Widgets")
      expect.same(SqlState.UniqueViolation, SqlState.violationOf(rows.repo("acme", "widgets")))
    }
  }

  pureTest("one commit of one repo is one snapshot") {
    // §4 item 5: CI retries, and a re-upload must replace rather than accumulate.
    withRows { rows =>
      val repo = rows.repo("acme", "idempotent")
      val _    = rows.snapshot(repo, commitSha = Rows.sha(11))
      expect.same(
        SqlState.UniqueViolation,
        SqlState.violationOf(rows.snapshot(repo, commitSha = Rows.sha(11)))
      )
    }
  }

  pureTest("a snapshot has as many tools as its upload merged indexes, and they key nothing") {
    // ADR 0049: scip-java and scip-go each produce a legitimate index of the same commit,
    // and `horizon upload` merges them into the commit's one snapshot.
    database.withConnection { connection =>
      val rows     = Rows(connection)
      val repo     = rows.repo("acme", "two-tools")
      val snapshot = rows.snapshot(repo, commitSha = Rows.sha(12))
      val tool     = "INSERT INTO snapshot_tool (snapshot_id, name, version) VALUES (?, ?, ?)"
      val _        = connection.exec(tool, snapshot, "scip-java", "0.12.3")
      val _        = connection.exec(tool, snapshot, "scip-go", "0.1.26")
      expect.same(
        2L,
        connection.count("SELECT count(*) FROM snapshot_tool WHERE snapshot_id = ?", snapshot)
      )
    }
  }

  pureTest("only a branch head carries a release mark") {
    // ADR 0050: `release_ref` is the tag a branch's head is also the release of. A plain
    // release's tag is its `ref`.
    withRows { rows =>
      val repo = rows.repo("acme", "marks")
      val head = rows.snapshot(repo, commitSha = Rows.sha(13), releaseRef = "refs/tags/v1")
      expect(head > 0) and expect.same(
        SqlState.CheckViolation,
        SqlState.violationOf(
          rows.snapshot(
            repo,
            commitSha = Rows.sha(14),
            kind = "release",
            ref = "refs/tags/v2",
            releaseRef = "refs/tags/v2"
          )
        )
      )
    }
  }

  pureTest("a commit sha must be a full sha, not an abbreviation or a ref") {
    // An abbreviation would slip past the idempotency key above and create a second
    // snapshot for a commit we already have.
    withRows { rows =>
      val repo = rows.repo("acme", "shas")
      expect.same(
        SqlState.CheckViolation,
        SqlState.violationOf(rows.snapshot(repo, commitSha = "a1b2c3d"))
      ) and
        expect.same(
          SqlState.CheckViolation,
          SqlState.violationOf(rows.snapshot(repo, commitSha = "refs/heads/main"))
        ) and
        // Uppercase hex is the same commit spelled differently, and would slip past the
        // idempotency key just as an abbreviation would. Git writes lowercase.
        expect.same(
          SqlState.CheckViolation,
          SqlState.violationOf(rows.snapshot(repo, commitSha = "A1" * 20))
        ) and
        // SHA-1 and SHA-256 repositories are both acceptable.
        expect(rows.snapshot(repo, commitSha = "b" * 40) > 0) and
        expect(rows.snapshot(repo, commitSha = "c" * 64, ref = "refs/heads/other") > 0)
    }
  }

  pureTest("a path appears once per snapshot") {
    withRows { rows =>
      val snapshot = rows.snapshot(rows.repo("acme", "paths"))
      val _        = rows.document(snapshot, "src/main/java/A.java")
      expect.same(
        SqlState.UniqueViolation,
        SqlState.violationOf(rows.document(snapshot, "src/main/java/A.java"))
      )
    }
  }

  pureTest("symbol digests must be the 128 bits the symbol layer produces") {
    // The width is chosen for the birthday bound (spec §2): a collision is navigation into
    // the wrong definition. A truncated digest would quietly raise that risk.
    database.withConnection { connection =>
      expect.same(
        SqlState.CheckViolation,
        SqlState.violationOf(
          connection.exec(
            """INSERT INTO symbol (symbol_hash, symbol_key, name_key, symbol_text, pkg_name, pkg_version, descriptors, is_sentinel_package) VALUES (?, ?, ?, 'x', 'jdk', '21', 'java/lang/String#', false)""",
            Array[Byte](1, 2, 3, 4, 5, 6, 7, 8),
            Array.fill[Byte](16)(0),
            Array.fill[Byte](16)(0)
          )
        )
      )
    }
  }

  pureTest("two leaf repos keep their identical sentinel symbols apart (spec §8.2)") {
    // The correctness invariant of §7 requirement 1, at the storage layer: both repos
    // emit byte-identical symbol *text*, and the rows must still be distinct, because the
    // hash is repo-scoped. Getting this wrong sends a user into another team's service.
    withRows { rows =>
      val sentinel = "scip-java maven . . minimized/Methods#"
      val left     = rows.repo("acme", "service-a")
      val right    = rows.repo("acme", "service-b")
      val leftId   = rows.symbol(sentinel, left)
      val rightId  = rows.symbol(sentinel, right)

      val (texts, hashes) = database.withConnection { connection =>
        val rowsFound = connection.query(
          "SELECT symbol_text, encode(symbol_hash, 'hex') FROM symbol WHERE id IN (?, ?)",
          leftId,
          rightId
        )(r => (r.getString(1), r.getString(2)))
        (rowsFound.map(_._1).distinct, rowsFound.map(_._2).distinct)
      }
      expect(leftId != rightId) and
        expect.same(Vector(sentinel), texts) and
        expect.same(2, hashes.size)
    }
  }

  pureTest("a shared library symbol is one identity whatever repo refers to it") {
    // The other half of the same decision (spec §8.1): a non-sentinel symbol must *not* be
    // repo-scoped, or the cross-repo join never happens at all.
    withRows { rows =>
      val guava =
        "scip-java maven maven/com.google.guava/guava 31.1-jre com/google/common/collect/ImmutableList#"
      val consumerA = rows.repo("acme", "consumer-a")
      val consumerB = rows.repo("acme", "consumer-b")
      val interned  = rows.symbol(guava, consumerA)
      // The second repo interning the same symbol collides on symbol_hash, which is
      // exactly how ingest's batched upsert dedupes it into one row.
      expect.same(SqlState.UniqueViolation, SqlState.violationOf(rows.symbol(guava, consumerB))) and
        expect(interned > 0)
    }
  }

  pureTest("the unknown-package sentinel is not a package") {
    // §7 requirement 2: it would otherwise head the onboarding queue forever, and nobody
    // can onboard `.`.
    withRows { rows =>
      expect.same(SqlState.CheckViolation, SqlState.violationOf(rows.pkg(".", "."))) and
        expect.same(
          SqlState.CheckViolation,
          SqlState.violationOf(rows.pkg("maven/com.example/lib", "."))
        )
    }
  }

  pureTest("a posting with no references is a definition-only file, not a contradiction") {
    // `ref_count` counts references, and the occurrence that defines a symbol is not a
    // reference to it (see the column comment): a file that only defines the symbol, with
    // no caller anywhere in it, legitimately has zero. `has_definition` is what records
    // that the definition itself exists.
    withRows { rows =>
      val repo     = rows.repo("acme", "refcount")
      val snapshot = rows.snapshot(repo)
      val document = rows.document(snapshot, "A.java")
      val symbol   = rows.symbol("scip-java maven jdk 21 java/lang/String#", repo)
      rows.posting(symbol, document, snapshot, repo, refCount = 0, hasDefinition = true)
      expect(true)
    }
  }

  pureTest("a posting cannot claim a negative number of references") {
    withRows { rows =>
      val repo     = rows.repo("acme", "refcount-negative")
      val snapshot = rows.snapshot(repo)
      val document = rows.document(snapshot, "A.java")
      val symbol   = rows.symbol("scip-java maven jdk 21 java/lang/Object#", repo)
      expect.same(
        SqlState.CheckViolation,
        SqlState.violationOf(rows.posting(symbol, document, snapshot, repo, refCount = -1))
      )
    }
  }

  pureTest("relationship flags stay within the four bits that exist") {
    withRows { rows =>
      val repo     = rows.repo("acme", "flags")
      val snapshot = rows.snapshot(repo)
      val parent   = rows.symbol("scip-java maven . . minimized/Overrides#", repo)
      val child    = rows.symbol("scip-java maven . . minimized/Overrides#Child#", repo)
      rows.relationship(snapshot, child, parent, flags = 2)
      expect.same(
        SqlState.CheckViolation,
        SqlState.violationOf(rows.relationship(snapshot, parent, child, flags = 16))
      )
    }
  }

  pureTest("dropping a snapshot drops everything it owns and nothing it shares") {
    // Retention (§3) is a DELETE on `snapshot`. If any of these did not cascade, GC would
    // leave rows pointing at a snapshot that no longer exists; if `symbol` cascaded, a
    // reference from another repository would lose its target for no reason.
    withRows { rows =>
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

      database.withConnection { connection =>
        val _ = connection.exec(
          "INSERT INTO snapshot_warning (snapshot_id, kind, detail) VALUES (?, 'blob_sha_mismatch', 'dirty tree')",
          snapshot
        )
        val _ = connection.exec(
          """INSERT INTO rejected_range
               (snapshot_id, document_id, occurrence_index, symbol_text, enclosing,
                start_line, start_character, end_line, end_character)
             VALUES (?, ?, 0, 'local 0', false, 3, 9, 3, 4)""",
          snapshot,
          document
        )
        val _ = connection.exec("DELETE FROM snapshot WHERE id = ?", snapshot)

        def remaining(table: String, column: String = "snapshot_id"): Long =
          connection.count(s"SELECT count(*) FROM $table WHERE $column = ?", snapshot)

        expect.same(0L, remaining("document")) and
          expect.same(0L, remaining("definition")) and
          expect.same(0L, remaining("symbol_document")) and
          expect.same(0L, remaining("symbol_relationship")) and
          expect.same(0L, remaining("package_provided_by")) and
          expect.same(0L, remaining("package_consumed_by")) and
          expect.same(0L, remaining("snapshot_warning")) and
          expect.same(0L, remaining("rejected_range")) and
          // The shared vocabulary survives: another repo's reference to Integer# still
          // resolves, and `package` itself is not snapshot-owned.
          expect.same(
            2L,
            connection.count("SELECT count(*) FROM symbol WHERE id IN (?, ?)", defined, referred)
          ) and
          expect.same(1L, connection.count("SELECT count(*) FROM package WHERE id = ?", library))
      }
    }
  }

  pureTest("an alias pair is ordered by its names' bytes, whatever the database's collation") {
    // ADR 0051, V24. Ingest orders a pair before it writes it, so the check has to be an
    // order ingest can compute for itself. A database created with a language's collation
    // (RDS's default) ignores punctuation, and sorts these two names the other way round
    // than their bytes: `e` before `m`, where the bytes have `-` before `e`.
    val Dashed     = "maven/com.example/cont-management"
    val Plain      = "maven/com.example/content-activity"
    val linguistic =
      TestPostgres.migrated("invariants_alias_order", TestPostgres.Collation.Linguistic)
    linguistic.withConnection { connection =>
      val rows                              = Rows(connection)
      val snapshot                          = rows.snapshot(rows.repo("acme", "aliased"))
      def insert(a: String, b: String): Int =
        connection.exec(
          """INSERT INTO snapshot_package_alias (snapshot_id, name_a, name_b, inferred)
             VALUES (?, ?, ?, false)""",
          snapshot,
          a,
          b
        )
      // Or this test shows nothing: the database does order them against their bytes.
      val orders = connection.queryOne(
        """SELECT ?::text < ?::text, ?::text COLLATE "C" < ?::text COLLATE "C"""",
        Dashed,
        Plain,
        Dashed,
        Plain
      )(row => (row.getBoolean(1), row.getBoolean(2)))
      expect.same((false, true), orders) and
        expect.same(SqlState.CheckViolation, SqlState.violationOf(insert(Plain, Dashed))) and
        expect.same(1, insert(Dashed, Plain))
    }
  }

  pureTest("a repository's postings live in exactly one partition") {
    // What makes GC partition-local. Routing by hash means we cannot predict *which*
    // partition a repo lands in, but "all of one repo in one place, and the estate spread
    // over several" is the property the design actually rests on.
    withRows { rows =>
      val results = (1 to 12).map { n =>
        val repo     = rows.repo("spread", s"repo-$n")
        val snapshot = rows.snapshot(repo, commitSha = Rows.sha(100 + n))
        val document = rows.document(snapshot, "A.java")
        val symbol   = rows.symbol(s"scip-java maven . . spread$n/A#", repo)
        rows.posting(symbol, document, snapshot, repo)
        rows.posting(symbol, rows.document(snapshot, "B.java"), snapshot, repo)
        val partitions = database.withConnection {
          _.query(
            "SELECT DISTINCT tableoid::regclass::text FROM symbol_document WHERE repo_id = ?",
            repo
          )(_.getString(1))
        }
        (expect.same(1, partitions.size), partitions.head)
      }
      val singlePartition = results.map(_._1).foldLeft(success)(_ and _)
      val placements      = results.map(_._2)
      singlePartition and expect(placements.distinct.sizeIs > 1)
    }
  }
}
