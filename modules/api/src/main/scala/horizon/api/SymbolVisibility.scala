package horizon.api

import skunk.Fragment
import skunk.implicits.*

/** Whether a viewer may learn that a symbol exists (spec §5): only from a `ready` snapshot
  * they can read, which either defines the symbol or references it. Both say nothing the
  * viewer could not read off a file of that snapshot.
  *
  * [[referenced]] is what makes a symbol of something Horizon has not indexed (the JDK, a
  * third-party library) reachable at all: no snapshot defines it, and its callers are the
  * only place it occurs.
  */
object SymbolVisibility {

  /** `alias` names a `symbol` row in the enclosing statement. */
  def defined(alias: String): Fragment[RepoAccess] =
    sql"""EXISTS (
            SELECT 1
              FROM definition d
              JOIN snapshot s ON s.id = d.snapshot_id
              JOIN repo r ON r.id = s.repo_id
             WHERE d.symbol_id = #$alias.id
               AND s.status = 'ready'
               AND ${RepoAccess.visible("r")}
          )"""

  /** `alias` names a `symbol` row in the enclosing statement.
    *
    * `symbol_document` has no index on `symbol_id` alone, so the denormalized `symbol_key`
    * is part of the predicate: Postgres then probes `symbol_document_by_key` instead of
    * scanning all 16 partitions. `symbol_id` keeps the answer to this one version of the
    * symbol.
    */
  def referenced(alias: String): Fragment[RepoAccess] =
    sql"""EXISTS (
            SELECT 1
              FROM symbol_document sd
              JOIN snapshot s ON s.id = sd.snapshot_id
              JOIN repo r ON r.id = s.repo_id
             WHERE sd.symbol_key = #$alias.symbol_key
               AND sd.symbol_id = #$alias.id
               AND s.status = 'ready'
               AND ${RepoAccess.visible("r")}
          )"""
}
