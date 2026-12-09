package db.migration

import cats.effect.unsafe.IORuntime
import org.flywaydb.core.api.migration.{BaseJavaMigration, Context}

import horizon.db.SymbolNameKeys

/** ADR 0051: a symbol under another name of its package is found by a join.
  *
  * A symbol's names are its own key and the keys of the same scheme and descriptors under
  * the packages aliased to its own. A key is a digest only `horizon.scip.SymbolKeys`
  * computes, so the names could not be reached in SQL, and whatever follows names over
  * and over, the implementations walk most of all, had to leave the database at every
  * step. `symbol.name_key` is what makes it a join: the digest of the scheme and the
  * descriptors, with no package in it. Two rows with one name key whose packages are
  * aliased are one symbol, and the `symbol_twin` view says so.
  *
  * A class and not a SQL file for the reason `V19__Symbol_key_with_scheme` is one: the
  * column is filled by `SymbolKeys`, and by nothing else. [[SymbolNameKeys]] is the work,
  * the column's and the view's definitions with it, so that the column is never seen
  * empty; this is the one place its `IO` is run, since Flyway calls a migration
  * synchronously.
  */
class V23__Symbol_name_key extends BaseJavaMigration {

  override def migrate(context: Context): Unit = {
    val _ = SymbolNameKeys.migrate(context.getConnection).unsafeRunSync()(using IORuntime.global)
  }
}
