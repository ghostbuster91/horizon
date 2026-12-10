package horizon.db

import scodec.bits.ByteVector
import weaver.SimpleIOSuite

import horizon.scip.{Digest128, RepoId, ScipSymbol, SymbolKeys}

import Jdbc.*

/** What a migration does to rows written under the schema before it: each test migrates as
  * far as the version before, writes what a deployment would hold, and migrates on.
  */
object MigrationStepsSuite extends SimpleIOSuite {

  private def upTo(database: TestPostgres.Database, version: String): Unit = {
    val _ = Migrations.runUpTo(database.jdbcUrl, database.user, database.password, version)
  }

  private def migrate(database: TestPostgres.Database): Unit = {
    val _ = Migrations.run(database.jdbcUrl, database.user, database.password)
  }

  private def repo(connection: java.sql.Connection, name: String): Long =
    connection.insertId(
      """INSERT INTO repo (ghe_org, ghe_name, default_branch, visibility)
         VALUES ('acme', ?, 'main', 'internal') RETURNING id""",
      name
    )

  /** A snapshot as V17 had it: named by its tool. */
  private def toolSnapshot(
      connection: java.sql.Connection,
      repoId: Long,
      commit: Int,
      tool: String,
      status: String = "ready",
      ref: String = "refs/heads/main",
      indexedMinutesAgo: Int = 0
  ): Long =
    connection.insertId(
      """INSERT INTO snapshot
           (repo_id, commit_sha, ref, kind, tool_name, tool_version, project_root, status,
            indexed_at)
         VALUES (?, ?, ?, 'branch_head', ?, '1.0', 'file:///build/', ?,
                 now() - make_interval(mins => ?))
         RETURNING id""",
      repoId,
      Rows.sha(commit),
      ref,
      tool,
      status,
      indexedMinutesAgo
    )

  pureTest("V18 keeps one snapshot of a commit two tools indexed, and its tool as a row") {
    // ADR 0049 decision 2: a `ready` one over any other, then the one indexed last.
    val database = TestPostgres.create("step_one_snapshot")
    upTo(database, "17")
    val (readyKept, newestKept, olderHead) = database.withConnection { connection =>
      val mixed = repo(connection, "mixed")
      val ready = toolSnapshot(connection, mixed, 1, "scip-go", indexedMinutesAgo = 30)
      val _     = toolSnapshot(connection, mixed, 1, "scip-java", status = "failed")
      val both  = repo(connection, "both")
      val _     = toolSnapshot(connection, both, 2, "scip-java", indexedMinutesAgo = 20)
      val newer = toolSnapshot(connection, both, 2, "scip-go", indexedMinutesAgo = 10)
      // One ref, two tools' heads at two commits: a ref has one head.
      val apart = repo(connection, "apart")
      val older = toolSnapshot(connection, apart, 3, "scip-java", indexedMinutesAgo = 20)
      val _     = toolSnapshot(connection, apart, 4, "scip-go", indexedMinutesAgo = 10)
      (ready, newer, older)
    }
    migrate(database)
    database.withConnection { connection =>
      val kept = connection.query(
        """SELECT s.id, s.status, t.name, t.version
             FROM snapshot s JOIN snapshot_tool t ON t.snapshot_id = s.id
            ORDER BY s.id"""
      )(r => (r.getLong(1), r.getString(2), r.getString(3), r.getString(4)))
      expect.same(4, kept.size) and
        expect(kept.contains((readyKept, "ready", "scip-go", "1.0"))) and
        expect(kept.contains((newestKept, "ready", "scip-go", "1.0"))) and
        expect(kept.contains((olderHead, "superseded", "scip-java", "1.0")))
    }
  }

  /** The key as it was built before ADR 0048: no scheme, the old domain tags. */
  private def oldKey(symbol: ScipSymbol.Global, repo: Long): Digest128 = {
    def framed(field: String): ByteVector = {
      val bytes = ByteVector.encodeUtf8(field).fold(throw _, identity)
      ByteVector.fromInt(bytes.size.toInt) ++ bytes
    }
    val rest = ByteVector.encodeUtf8(symbol.descriptors).fold(throw _, identity)
    Digest128.sha256(
      if symbol.isSentinelPackage then
        ByteVector(0x12.toByte) ++ ByteVector.fromLong(repo) ++ framed(symbol.packageName) ++ rest
      else ByteVector(0x11.toByte) ++ framed(symbol.packageName) ++ rest
    )
  }

  private def global(text: String): ScipSymbol.Global =
    ScipSymbol.parse(text) match {
      case Right(symbol: ScipSymbol.Global) => symbol
      case other                            => throw AssertionError(s"not a global symbol: $text ($other)")
    }

  /** A `symbol` row as it was before V19, hashed for `repo` and keyed the old way. */
  private def oldSymbol(connection: java.sql.Connection, text: String, repo: Long): Long = {
    val symbol = global(text)
    connection.insertId(
      """INSERT INTO symbol
           (symbol_hash, symbol_key, symbol_text, pkg_name, pkg_version, descriptors,
            is_sentinel_package)
         VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id""",
      SymbolKeys.symbolHash(symbol, RepoId(repo)).toBytes,
      oldKey(symbol, repo).toBytes,
      symbol.text,
      symbol.packageName,
      symbol.packageVersion,
      symbol.descriptors,
      symbol.isSentinelPackage
    )
  }

  pureTest("V23 gives every symbol its name key, by SymbolKeys itself, and pairs twins by it") {
    val Js       = "scip-java maven maven/com.example/foo_sjs1_3 1.0.0 com/example/Foo#"
    val Other    = "scip-java maven maven/com.example/foo_sjs1_3 1.0.0 com/example/Bar#"
    val Jvm      = "scip-java maven maven/com.example/foo_3 1.0.0 com/example/Foo#"
    val database = TestPostgres.create("step_name_key")
    upTo(database, "22")
    val ids = database.withConnection { connection =>
      val repoId   = repo(connection, "foo")
      val snapshot = connection.insertId(
        """INSERT INTO snapshot (repo_id, commit_sha, ref, kind, project_root, status)
           VALUES (?, ?, 'refs/heads/main', 'branch_head', 'file:///build/', 'ready')
           RETURNING id""",
        repoId,
        Rows.sha(1)
      )
      val rows = Rows(connection)
      rows.provides(rows.pkg("maven/com.example/foo_3", "1.0.0"), snapshot)
      rows.alias(snapshot, "maven/com.example/foo_3", "maven/com.example/foo_sjs1_3")
      List(Js, Other, Jvm, Sentinel).map { text =>
        val symbol = global(text)
        text -> connection.insertId(
          """INSERT INTO symbol
               (symbol_hash, symbol_key, symbol_text, pkg_name, pkg_version, descriptors,
                is_sentinel_package)
             VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id""",
          SymbolKeys.symbolHash(symbol, RepoId(repoId)).toBytes,
          SymbolKeys.symbolKey(symbol, RepoId(repoId)).toBytes,
          symbol.text,
          symbol.packageName,
          symbol.packageVersion,
          symbol.descriptors,
          symbol.isSentinelPackage
        )
      }
    }
    migrate(database)
    database.withConnection { connection =>
      val stored = ids.map { (text, id) =>
        text -> connection
          .query("SELECT name_key FROM symbol WHERE id = ?", id)(_.getBytes(1).toVector)
          .headOption
      }
      def key(text: String): Vector[Byte] =
        SymbolKeys.symbolKey(global(text), RepoId(0L)).toBytes.toVector
      val twins = connection
        .query("SELECT DISTINCT key, twin_key FROM symbol_twin")(r =>
          (r.getBytes(1).toVector, r.getBytes(2).toVector)
        )
        .toSet
      expect.same(
        ids.map((text, _) => text -> Some(SymbolKeys.nameKey(global(text)).toBytes.toVector)),
        stored
      ) and
        // One class under the package's two names is one name key; another class is another.
        expect(SymbolKeys.nameKey(global(Js)) == SymbolKeys.nameKey(global(Jvm))) and
        expect(SymbolKeys.nameKey(global(Js)) != SymbolKeys.nameKey(global(Other))) and
        // And the alias makes the two rows twins, each of the other. `Bar` has no row under
        // the JVM's name, so no twin.
        expect.same(Set((key(Js), key(Jvm)), (key(Jvm), key(Js))), twins)
    }
  }

  pureTest("V24 turns an alias pair held in the database's order into its bytes' order") {
    // What V21's check let in where the database's collation ignores punctuation: there
    // `content-activity` is the smaller name, and by its bytes `cont-management` is.
    val Dashed   = "maven/com.example/cont-management"
    val Plain    = "maven/com.example/content-activity"
    val database = TestPostgres.create("step_alias_order", TestPostgres.Collation.Linguistic)
    upTo(database, "23")
    database.withConnection { connection =>
      val rows                                               = Rows(connection)
      val snapshot                                           = rows.snapshot(repo(connection, "aliased"))
      def held(a: String, b: String, inferred: Boolean): Int =
        connection.exec(
          """INSERT INTO snapshot_package_alias (snapshot_id, name_a, name_b, inferred)
             VALUES (?, ?, ?, ?)""",
          snapshot,
          a,
          b,
          inferred
        )
      val _ = held(Plain, Dashed, inferred = true)
      // A pair both orders agree on stays as it is.
      val _ = held("maven/com.example/foo_2.13", "maven/com.example/foo_3", inferred = false)
    }
    migrate(database)
    val pairs = database.withConnection(
      _.query(
        """SELECT name_a, name_b, inferred FROM snapshot_package_alias
            ORDER BY name_a COLLATE "C""""
      )(row => (row.getString(1), row.getString(2), row.getBoolean(3)))
    )
    expect.same(
      Vector(
        (Dashed, Plain, true),
        ("maven/com.example/foo_2.13", "maven/com.example/foo_3", false)
      ),
      pairs
    )
  }

  private def posted(
      connection: java.sql.Connection,
      symbolId: Long,
      repo: Long,
      snapshot: Long,
      path: String
  ): Unit = {
    val document = connection.insertId(
      "INSERT INTO document (snapshot_id, relative_path) VALUES (?, ?) RETURNING id",
      snapshot,
      path
    )
    val _ = connection.exec(
      """INSERT INTO symbol_document
           (symbol_id, symbol_key, document_id, snapshot_id, repo_id, ref_count, has_definition)
         SELECT id, symbol_key, ?, ?, ?, 1, false FROM symbol WHERE id = ?""",
      document,
      snapshot,
      repo,
      symbolId
    )
  }

  private val Library  = "scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#bar()."
  private val Sentinel = "scip-java maven . . minimized/Methods#"
  private val Dropped  = "scip-java maven . . minimized/Removed#"

  pureTest("V19 re-keys every symbol and posting with the scheme, by SymbolKeys itself") {
    val database = TestPostgres.create("step_rekey")
    upTo(database, "18")
    val (repoId, library, sentinel, unused) = database.withConnection { connection =>
      val repoId   = repo(connection, "leaf")
      val snapshot = connection.insertId(
        """INSERT INTO snapshot (repo_id, commit_sha, ref, kind, project_root, status)
           VALUES (?, ?, 'refs/heads/main', 'branch_head', 'file:///build/', 'ready')
           RETURNING id""",
        repoId,
        Rows.sha(1)
      )
      val library  = oldSymbol(connection, Library, repoId)
      val sentinel = oldSymbol(connection, Sentinel, repoId)
      // A class the repository dropped: its snapshots are collected, its row is not.
      val unused = oldSymbol(connection, Dropped, repoId)
      posted(connection, library, repoId, snapshot, "src/A.java")
      posted(connection, sentinel, repoId, snapshot, "src/B.java")
      (repoId, library, sentinel, unused)
    }
    migrate(database)
    database.withConnection { connection =>
      def keys(symbolId: Long): (Option[Vector[Byte]], Vector[Vector[Byte]]) =
        (
          connection
            .query("SELECT symbol_key FROM symbol WHERE id = ?", symbolId)(_.getBytes(1).toVector)
            .headOption,
          connection.query("SELECT symbol_key FROM symbol_document WHERE symbol_id = ?", symbolId)(
            _.getBytes(1).toVector
          )
        )
      def expected(text: String): Vector[Byte] =
        SymbolKeys.symbolKey(global(text), RepoId(repoId)).toBytes.toVector
      expect.same((Some(expected(Library)), Vector(expected(Library))), keys(library)) and
        expect.same((Some(expected(Sentinel)), Vector(expected(Sentinel))), keys(sentinel)) and
        expect(expected(Library) != oldKey(global(Library), repoId).toBytes.toVector) and
        // Nothing says whose it is, so it cannot be re-keyed, and must not keep an old key.
        expect.same((None, Vector.empty), keys(unused))
    }
  }

  pureTest("V19 refuses a sentinel symbol that two repositories' snapshots use") {
    // Its hash has one repository in it, so this is a database something else broke.
    val database = TestPostgres.create("step_rekey_shared")
    upTo(database, "18")
    database.withConnection { connection =>
      val shared = oldSymbol(connection, Sentinel, repo(connection, "one"))
      List("one-again", "two").zipWithIndex.foreach { (name, index) =>
        val repoId   = repo(connection, name)
        val snapshot = connection.insertId(
          """INSERT INTO snapshot (repo_id, commit_sha, ref, kind, project_root, status)
             VALUES (?, ?, 'refs/heads/main', 'branch_head', 'file:///build/', 'ready')
             RETURNING id""",
          repoId,
          Rows.sha(index + 1)
        )
        posted(connection, shared, repoId, snapshot, "src/A.java")
      }
    }
    val failure = scala.util
      .Try(migrate(database))
      .failed
      .toOption
      .map(error => List.unfold(Option(error))(_.map(e => (e, Option(e.getCause)))))
      .getOrElse(Nil)
      .map(e => Option(e.getMessage).getOrElse(""))
    val version = database.withConnection(
      _.queryOne("SELECT max(version::int) FROM flyway_schema_history WHERE success")(_.getInt(1))
    )
    expect(failure.exists(_.contains("used by snapshots of 2 repositories"))) and
      expect.same(18, version)
  }
}
