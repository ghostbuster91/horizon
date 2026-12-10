package horizon.db

import java.sql.Connection

import cats.effect.IO
import cats.syntax.all.*

import horizon.scip.{ScipSymbol, SymbolKeys}

/** Adds `symbol.name_key` and the `symbol_twin` view over it (ADR 0051), as the migration
  * `db.migration.V23__Symbol_name_key`.
  *
  * The key is a digest of the row's own text, computed by [[SymbolKeys]] as every key is,
  * so the rows are read, keyed here and written back, a page at a time, between the
  * statement that adds the column and the one that requires it. Nothing else copies the
  * key: postings and edges reach a name key through their symbol.
  *
  * JDBC on the migration's own connection and inside its transaction, because that is
  * what Flyway hands a migration.
  */
object SymbolNameKeys {

  /** A `symbol` row whose text does not parse as the global symbol it was stored as. */
  final case class Unparseable(symbolId: Long, text: String)
      extends RuntimeException(s"symbol $symbolId is not a global SCIP symbol: $text")

  /** Rows read, keyed and written at a time. */
  private val BatchSize: Int = 5000

  /** How many rows it keyed. */
  def migrate(connection: Connection): IO[Long] =
    MigrationJdbc.update(connection, Sql.addColumn) *>
      fillFrom(connection, 0L, 0L) <*
      MigrationJdbc.update(connection, Sql.require) <*
      MigrationJdbc.update(connection, Sql.index) <*
      MigrationJdbc.update(connection, Sql.twins)

  /** Keyset pages over `symbol`, each written before the next is read. */
  private def fillFrom(connection: Connection, afterId: Long, done: Long): IO[Long] =
    page(connection, afterId).flatMap { rows =>
      rows.lastOption match {
        case None            => IO.pure(done)
        case Some((last, _)) =>
          rows.traverse(keyOf).flatMap(write(connection, _)) *>
            fillFrom(connection, last, done + rows.size)
      }
    }

  private def page(connection: Connection, afterId: Long): IO[Vector[(Long, String)]] =
    MigrationJdbc.prepared(connection, Sql.page).use { statement =>
      IO.blocking {
        statement.setLong(1, afterId)
        statement.setInt(2, BatchSize)
      } *> MigrationJdbc.results(statement)(r => (r.getLong(1), r.getString(2)))
    }

  private def keyOf(row: (Long, String)): IO[(Long, String)] =
    ScipSymbol.parse(row._2) match {
      case Right(symbol: ScipSymbol.Global) => IO.pure(row._1 -> SymbolKeys.nameKey(symbol).toHex)
      case _                                => IO.raiseError(Unparseable(row._1, row._2))
    }

  /** The keys travel as hex: the driver sends an array of strings as it is, and an array
    * of byte arrays only through a cast.
    */
  private def write(connection: Connection, keys: Vector[(Long, String)]): IO[Unit] =
    MigrationJdbc.prepared(connection, Sql.write).use { statement =>
      IO.blocking {
        val ids = connection.createArrayOf("int8", keys.map(k => Long.box(k._1)).toArray[AnyRef])
        val hex = connection.createArrayOf("text", keys.map(_._2).toArray[AnyRef])
        statement.setArray(1, ids)
        statement.setArray(2, hex)
        val _ = statement.executeUpdate()
      }
    }

  private object Sql {

    /** Sixteen bytes, as the table's other two digests are. */
    val addColumn: String =
      "ALTER TABLE symbol ADD COLUMN name_key bytea CHECK (octet_length(name_key) = 16)"

    val require: String =
      "ALTER TABLE symbol ALTER COLUMN name_key SET NOT NULL"

    /** From a symbol to its twins: the name key first, since it is what narrows; the
      * package name picks the aliased ones among the few rows that share it.
      */
    val index: String =
      "CREATE INDEX symbol_by_name ON symbol (name_key, pkg_name)"

    /** The same symbol under a name aliased to its package, one step: `key` is a symbol's
      * key and `twin_key` the key of the same scheme and descriptors in a package
      * `package_alias` pairs with its own. Never a sentinel symbol, which has no other
      * name.
      *
      * Only a twin some index has named is here, and no other could be found by its key:
      * postings, definitions and edges all point at a `symbol` row.
      *
      * Plain joins and nothing else, so that a statement reading it for one key is planned
      * as that statement's own joins. A symbol's versions share a key and each pairs with
      * each of its twin's, so whoever reads it asks for distinct keys.
      *
      * That is not how it was planned: joined on the name, `package_alias` is read whole.
      * `V25__aliases_by_name.sql` replaces this view with one that asks for the aliases by
      * name, and this text stays as what V23 ran.
      */
    val twins: String =
      """CREATE VIEW symbol_twin AS
         SELECT sym.symbol_key AS key, twin.symbol_key AS twin_key
           FROM symbol sym
           JOIN package_alias a ON a.name = sym.pkg_name
           JOIN symbol twin ON twin.name_key = sym.name_key AND twin.pkg_name = a.alias
          WHERE NOT sym.is_sentinel_package
            AND NOT twin.is_sentinel_package"""

    val page: String =
      "SELECT id, symbol_text FROM symbol WHERE id > ? ORDER BY id LIMIT ?"

    val write: String =
      """UPDATE symbol s
            SET name_key = decode(k.hex, 'hex')
           FROM unnest(?::bigint[], ?::text[]) AS k(id, hex)
          WHERE s.id = k.id"""
  }
}
