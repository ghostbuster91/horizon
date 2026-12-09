package db.migration

import cats.effect.unsafe.IORuntime
import org.flywaydb.core.api.migration.{BaseJavaMigration, Context}

import horizon.db.SymbolRekey

/** ADR 0048: the scheme is part of `symbol_key`, so every stored key is rewritten.
  *
  * A class, where every migration before it is a SQL file: the key is a digest that
  * `horizon.scip.SymbolKeys` computes, and it is computed there and nowhere else, this
  * migration included. A second copy of the hashing in SQL would be a second definition of
  * the key. Flyway finds this class in the package its SQL files are in
  * ([[horizon.db.Migrations.Location]]) and orders it by the version in its name.
  *
  * It runs in the migration's transaction, with the api and the worker stopped: a key
  * computed the new way finds nothing among keys stored the old way. [[SymbolRekey]] is
  * the work; this is the one place its `IO` is run, since Flyway calls a migration
  * synchronously.
  */
class V19__Symbol_key_with_scheme extends BaseJavaMigration {

  override def migrate(context: Context): Unit = {
    val _ = SymbolRekey.run(context.getConnection).unsafeRunSync()(using IORuntime.global)
  }
}
