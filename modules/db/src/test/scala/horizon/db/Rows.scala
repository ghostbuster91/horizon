package horizon.db

import java.sql.Connection

import horizon.scip.{RepoId, ScipSymbol, SymbolKeys}

/** Inserts rows, so the tests can spend their lines on the property being checked.
  *
  * Symbol digests go through `horizon.scip.SymbolKeys` rather than being invented here.
  * That is the point of the test dependency on `modules/scip`: the `bytea` widths and the
  * repo-scoping of sentinel symbols are only meaningful if the thing that produces the
  * keys and the thing that stores them agree.
  */
final class Rows(connection: Connection) {
  import Jdbc.*

  def repo(org: String, name: String, visibility: String = "internal"): Long =
    connection.insertId(
      """INSERT INTO repo (ghe_org, ghe_name, default_branch, visibility)
         VALUES (?, ?, ?, ?) RETURNING id""",
      org,
      name,
      "main",
      visibility
    )

  def snapshot(
      repoId: Long,
      commitSha: String = Rows.sha(1),
      kind: String = "branch_head",
      status: String = "ready",
      ref: String = "refs/heads/main",
      releaseRef: String | Null = null
  ): Long =
    connection.insertId(
      """INSERT INTO snapshot
           (repo_id, commit_sha, ref, kind, release_ref, project_root, status, indexed_at)
         VALUES (?, ?, ?, ?, ?, 'file:///build/repo/', ?, clock_timestamp()) RETURNING id""",
      repoId,
      commitSha,
      ref,
      kind,
      releaseRef,
      status
    )

  /** A package alias held by a snapshot (ADR 0051), stored smaller name first: by the
    * names' bytes (V24), which `"C"` is, whatever the database's own collation.
    */
  def alias(snapshotId: Long, one: String, other: String, inferred: Boolean = false): Unit = {
    val _ = connection.exec(
      """INSERT INTO snapshot_package_alias (snapshot_id, name_a, name_b, inferred)
         SELECT ?, LEAST(n.one, n.other), GREATEST(n.one, n.other), ?
           FROM (SELECT ?::text COLLATE "C" AS one, ?::text COLLATE "C" AS other) n""",
      snapshotId,
      inferred,
      one,
      other
    )
  }

  /** A copy a repository stated (ADR 0051): `carrier` carries `carried`, each at a version. */
  def copy(repoId: Long, carrier: (String, String), carried: (String, String)): Unit = {
    val _ = connection.exec(
      """INSERT INTO package_copy (repo_id, name_a, version_a, name_b, version_b)
         VALUES (?, ?, ?, ?, ?)""",
      repoId,
      carrier._1,
      carrier._2,
      carried._1,
      carried._2
    )
  }

  def document(snapshotId: Long, path: String): Long =
    connection.insertId(
      """INSERT INTO document (snapshot_id, relative_path, language, git_blob_sha, line_count)
         VALUES (?, ?, 'java', ?, 42) RETURNING id""",
      snapshotId,
      path,
      Rows.sha(7)
    )

  /** Interns a symbol the way ingest will: parse the string, derive both keys against the
    * owning repository, store the parsed fields alongside them.
    */
  def symbol(symbolText: String, repoId: Long): Long = {
    val global = ScipSymbol.parse(symbolText) match {
      case Right(g: ScipSymbol.Global) => g
      case other                       => throw AssertionError(s"not a global symbol: $symbolText ($other)")
    }
    val keys = SymbolKeys.of(global, RepoId(repoId))
    connection.insertId(
      """INSERT INTO symbol
           (symbol_hash, symbol_key, name_key, symbol_text, pkg_name, pkg_version, descriptors,
            display_name, kind_num, is_sentinel_package)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
      keys.hash.toBytes,
      keys.key.toBytes,
      SymbolKeys.nameKey(global).toBytes,
      global.text,
      global.packageName,
      global.packageVersion,
      global.descriptors,
      global.fallbackDisplayName.orNull,
      7,
      global.isSentinelPackage
    )
  }

  def symbolKeyOf(symbolId: Long): Array[Byte] =
    connection.queryOne("SELECT symbol_key FROM symbol WHERE id = ?", symbolId)(_.getBytes(1))

  def definition(symbolId: Long, snapshotId: Long, documentId: Long): Unit = {
    val _ = connection.exec(
      """INSERT INTO definition
           (symbol_id, snapshot_id, document_id, sl, sc, el, ec,
            enclosing_sl, enclosing_sc, enclosing_el, enclosing_ec, documentation, signature_text)
         VALUES (?, ?, ?, 2, 13, 2, 20, 2, 0, 27, 1, ARRAY['Example docstring.'], 'public class Methods')""",
      symbolId,
      snapshotId,
      documentId
    )
  }

  def posting(
      symbolId: Long,
      documentId: Long,
      snapshotId: Long,
      repoId: Long,
      refCount: Int = 1,
      hasDefinition: Boolean = false
  ): Unit = {
    val _ = connection.exec(
      """INSERT INTO symbol_document
           (symbol_id, symbol_key, document_id, snapshot_id, repo_id, ref_count, has_definition)
         VALUES (?, ?, ?, ?, ?, ?, ?)""",
      symbolId,
      symbolKeyOf(symbolId),
      documentId,
      snapshotId,
      repoId,
      refCount,
      hasDefinition
    )
  }

  def relationship(snapshotId: Long, from: Long, to: Long, flags: Int = 3): Unit = {
    val _ = connection.exec(
      "INSERT INTO symbol_relationship (snapshot_id, from_symbol_id, to_symbol_id, flags) VALUES (?, ?, ?, ?)",
      snapshotId,
      from,
      to,
      flags
    )
  }

  def pkg(name: String, version: String): Long =
    connection.insertId(
      "INSERT INTO package (name, version) VALUES (?, ?) RETURNING id",
      name,
      version
    )

  def provides(packageId: Long, snapshotId: Long): Unit = {
    val _ = connection.exec(
      "INSERT INTO package_provided_by (package_id, snapshot_id) VALUES (?, ?)",
      packageId,
      snapshotId
    )
  }

  def consumes(packageId: Long, snapshotId: Long): Unit = {
    val _ = connection.exec(
      "INSERT INTO package_consumed_by (package_id, snapshot_id) VALUES (?, ?)",
      packageId,
      snapshotId
    )
  }

  /** A build-resolved dependency (ADR 0036). The snapshot then has a dependency list. */
  def dependsOn(packageId: Long, snapshotId: Long, scope: String = ""): Unit = {
    val _ = connection.exec(
      "INSERT INTO snapshot_dependency (snapshot_id, package_id, scope) VALUES (?, ?, NULLIF(?, ''))",
      snapshotId,
      packageId,
      scope
    )
    hasDependencyList(snapshotId)
  }

  /** A snapshot whose upload sent a dependency list, even an empty one (ADR 0036). */
  def hasDependencyList(snapshotId: Long): Unit = {
    val _ = connection.exec(
      "UPDATE snapshot SET has_dependency_list = true WHERE id = ?",
      snapshotId
    )
  }
}

object Rows {

  /** A syntactically valid commit sha. Digits are hex, so zero-padding a number is enough
    * and the number shows which one it is.
    */
  def sha(seed: Int): String = f"$seed%040d"
}
