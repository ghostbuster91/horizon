package horizon.scip

/** Surrogate identifier of a `repo` row.
  *
  * It participates in the hash of sentinel-package symbols (see [[SymbolKeys]]), which
  * makes it load-bearing: it must stay stable for as long as any snapshot of that
  * repository is stored. The surrogate key is used rather than `(ghe_org, ghe_name)`
  * precisely so that renaming a repository on GHE does not invalidate its symbols —
  * the trade is that deleting and re-creating a `repo` row requires a re-ingest.
  *
  * Declared `<: Long`: the bound still stops a bare `Long` being passed as a repository,
  * and it lets the compiler see that a `RepoId` is not a tuple, which the database layer's
  * codec composition needs in order to reduce its match types.
  */
opaque type RepoId <: Long = Long

object RepoId {
  def apply(value: Long): RepoId = value

  extension (id: RepoId) def value: Long = id
}
