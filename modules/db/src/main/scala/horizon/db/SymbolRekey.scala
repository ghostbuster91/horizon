package horizon.db

import java.sql.Connection

import cats.effect.IO
import cats.syntax.all.*

import horizon.scip.{RepoId, ScipSymbol, SymbolKeys}

/** Recomputes every stored `symbol_key` (ADR 0048), for the migration that put the scheme
  * into the key (`db.migration.V19__Symbol_key_with_scheme`).
  *
  * Two tables hold a key. `symbol` stores each symbol's text, so its key is recomputed from
  * the row by [[SymbolKeys]]; `symbol_document` copies the key and is updated from `symbol`.
  *
  * A sentinel symbol's key also takes its repository, which the row does not name. It is
  * the repository of the snapshots that use the row: three tables point at a symbol
  * (`definition`, `symbol_document`, `symbol_relationship`), each through a snapshot, and a
  * sentinel row's hash has its repository in it, so every use of one row is one
  * repository's. A row used by two is a database this cannot re-key, and fails it.
  *
  * A sentinel row no snapshot uses is deleted, since nothing says whose it is. Left with
  * its old key it would be picked up again by its repository's next upload (ingest finds a
  * row by its hash and never rewrites its key) and disagree with its own postings.
  *
  * JDBC on the migration's own connection and inside its transaction, because that is
  * what Flyway hands a migration.
  */
object SymbolRekey {

  import MigrationJdbc.{prepared, query, results, update}

  /** What one run did. */
  final case class Summary(rekeyed: Long, unusedSentinelsDeleted: Int, postingsUpdated: Int)

  /** A sentinel `symbol` row is used by snapshots of more than one repository. */
  final case class SharedSentinel(symbolId: Long, repositories: Int)
      extends RuntimeException(
        s"sentinel symbol $symbolId is used by snapshots of $repositories repositories, so " +
          "its key has no one repository to take (ADR 0048)"
      )

  /** A `symbol` row whose text does not parse as the global symbol it was stored as. */
  final case class Unparseable(symbolId: Long, text: String)
      extends RuntimeException(s"symbol $symbolId is not a global SCIP symbol: $text")

  /** Rows read, keyed and staged at a time. */
  private val BatchSize: Int = 5000

  def run(connection: Connection): IO[Summary] =
    for {
      _      <- update(connection, Sql.sentinelUse)
      shared <-
        query(connection, Sql.sharedSentinel)(r => SharedSentinel(r.getLong(1), r.getInt(2)))
      _        <- shared.headOption.traverse_(IO.raiseError)
      deleted  <- update(connection, Sql.deleteUnusedSentinels)
      _        <- update(connection, Sql.stage)
      rekeyed  <- rekeyFrom(connection, 0L, 0L)
      _        <- update(connection, Sql.applyKeys)
      postings <- update(connection, Sql.copyToPostings)
    } yield Summary(rekeyed, deleted, postings)

  /** Keyset pages over `symbol`, each staged before the next is read. */
  private def rekeyFrom(connection: Connection, afterId: Long, done: Long): IO[Long] =
    page(connection, afterId).flatMap { rows =>
      rows.lastOption match {
        case None       => IO.pure(done)
        case Some(last) =>
          rows.traverse(keyOf).flatMap(stage(connection, _)) *>
            rekeyFrom(connection, last.id, done + rows.size)
      }
    }

  private final case class Row(id: Long, text: String, sentinel: Boolean, repo: Option[Long])

  private def page(connection: Connection, afterId: Long): IO[Vector[Row]] =
    prepared(connection, Sql.page).use { statement =>
      IO.blocking {
        statement.setLong(1, afterId)
        statement.setInt(2, BatchSize)
      } *> results(statement) { r =>
        val repo = r.getLong(4)
        Row(r.getLong(1), r.getString(2), r.getBoolean(3), Option.unless(r.wasNull())(repo))
      }
    }

  /** The row's new key. A global symbol's needs no repository; a sentinel's is the one its
    * snapshots belong to, which [[Sql.deleteUnusedSentinels]] has made sure it has.
    */
  private def keyOf(row: Row): IO[(Long, String)] =
    ScipSymbol.parse(row.text) match {
      case Right(symbol: ScipSymbol.Global) =>
        val repo = RepoId(row.repo.getOrElse(0L))
        IO.raiseWhen(symbol.isSentinelPackage && row.repo.isEmpty)(
          IllegalStateException(s"sentinel symbol ${row.id} has no repository")
        ).as(row.id -> SymbolKeys.symbolKey(symbol, repo).toHex)
      case _ => IO.raiseError(Unparseable(row.id, row.text))
    }

  /** The keys travel as hex: the driver sends an array of strings as it is, and an array
    * of byte arrays only through a cast.
    */
  private def stage(connection: Connection, keys: Vector[(Long, String)]): IO[Unit] =
    prepared(connection, Sql.stageKeys).use { statement =>
      IO.blocking {
        val ids = connection.createArrayOf("int8", keys.map(k => Long.box(k._1)).toArray[AnyRef])
        val hex = connection.createArrayOf("text", keys.map(_._2).toArray[AnyRef])
        statement.setArray(1, ids)
        statement.setArray(2, hex)
        val _ = statement.executeUpdate()
      }
    }

  private object Sql {

    /** Each used sentinel symbol with the repository, or repositories, using it. */
    val sentinelUse: String =
      """CREATE TEMP TABLE symbol_rekey_use ON COMMIT DROP AS
         SELECT u.symbol_id, min(sn.repo_id) AS repo_id, count(DISTINCT sn.repo_id) AS repos
           FROM (SELECT symbol_id, snapshot_id FROM definition
                 UNION ALL
                 SELECT symbol_id, snapshot_id FROM symbol_document
                 UNION ALL
                 SELECT from_symbol_id, snapshot_id FROM symbol_relationship
                 UNION ALL
                 SELECT to_symbol_id, snapshot_id FROM symbol_relationship) u
           JOIN symbol s ON s.id = u.symbol_id AND s.is_sentinel_package
           JOIN snapshot sn ON sn.id = u.snapshot_id
          GROUP BY u.symbol_id"""

    val sharedSentinel: String =
      "SELECT symbol_id, repos FROM symbol_rekey_use WHERE repos > 1 ORDER BY symbol_id LIMIT 1"

    val deleteUnusedSentinels: String =
      """DELETE FROM symbol s
          WHERE s.is_sentinel_package
            AND NOT EXISTS (SELECT 1 FROM symbol_rekey_use u WHERE u.symbol_id = s.id)"""

    val stage: String =
      """CREATE TEMP TABLE symbol_rekey_key (
           id         bigint PRIMARY KEY,
           symbol_key bytea  NOT NULL
         ) ON COMMIT DROP"""

    val page: String =
      """SELECT s.id, s.symbol_text, s.is_sentinel_package, u.repo_id
           FROM symbol s
           LEFT JOIN symbol_rekey_use u ON u.symbol_id = s.id
          WHERE s.id > ?
          ORDER BY s.id
          LIMIT ?"""

    val stageKeys: String =
      """INSERT INTO symbol_rekey_key (id, symbol_key)
         SELECT k.id, decode(k.hex, 'hex') FROM unnest(?::bigint[], ?::text[]) AS k(id, hex)"""

    val applyKeys: String =
      """UPDATE symbol s
            SET symbol_key = k.symbol_key
           FROM symbol_rekey_key k
          WHERE k.id = s.id"""

    /** Every partition's copy, from the row it is a copy of. */
    val copyToPostings: String =
      """UPDATE symbol_document sd
            SET symbol_key = s.symbol_key
           FROM symbol s
          WHERE s.id = sd.symbol_id
            AND sd.symbol_key IS DISTINCT FROM s.symbol_key"""
  }
}
