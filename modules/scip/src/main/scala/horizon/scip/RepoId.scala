package horizon.scip

/** Surrogate identifier of a `repo` row.
  *
  * It participates in the hash of sentinel-package symbols (see [[SymbolKeys]]), which
  * makes it load-bearing: it must stay stable for as long as any snapshot of that
  * repository is stored. The surrogate key is used rather than `(ghe_org, ghe_name)`
  * precisely so that renaming a repository on GHE does not invalidate its symbols —
  * the trade is that deleting and re-creating a `repo` row requires a re-ingest.
  */
opaque type RepoId = Long

object RepoId:
  def apply(value: Long): RepoId = value

  extension (id: RepoId) def value: Long = id
