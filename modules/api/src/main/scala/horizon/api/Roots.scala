package horizon.api

import zio.ZIO
import zio.query.ZQuery

/** Spec §6's `Query` root. `viewer` is the one field that reads [[ViewerContext]] for
  * itself rather than delegating to a resolver that happens to need it (it has nothing
  * else to compute) — everything else is a thin dispatch to the file that owns the SQL.
  */
final case class Query(
    viewer: ZQuery[ViewerContext, Throwable, User],
    repository: RepositoryArgs => ZQuery[ViewerContext, Throwable, Option[Repository]],
    repositories: RepositoriesArgs => ZQuery[ViewerContext, Throwable, RepositoryConnection],
    symbol: SymbolArgs => ZQuery[ViewerContext, Throwable, Option[Symbol]],
    searchSymbols: SearchSymbolsArgs => ZQuery[ViewerContext, Throwable, SymbolConnection],
    unprovidedPackages: UnprovidedPackagesArgs => ZQuery[
      ViewerContext,
      Throwable,
      UnprovidedPackageConnection
    ],
    ingestJob: IngestJobArgs => ZQuery[ViewerContext, Throwable, Option[IngestJob]]
)

/** Spec §6's ingest control plane mutations — the only two fields in this schema that
  * need to know *who is asking* (CI's bearer credential), which is why `Mutation`'s `R` is
  * `ViewerContext` and `Query`'s effectively is not (every other field ignores it).
  */
final case class Mutation(
    createIndexUpload: CreateIndexUploadArgs => ZQuery[ViewerContext, Throwable, IndexUpload],
    finalizeIndexUpload: FinalizeIndexUploadArgs => ZQuery[ViewerContext, Throwable, IngestJob]
)

object Roots {

  def query(env: Env): Query =
    Query(
      viewer = viewerQuery,
      repository = args => RepositoryResolver.repository(args, env),
      repositories = args => RepositoryResolver.repositories(args, env),
      symbol = args => symbolQuery(args, env),
      searchSymbols = args => SymbolSearch.search(args, env),
      unprovidedPackages = args => PackageResolver.unprovidedPackages(args, env),
      ingestJob = args => IngestResolver.ingestJob(args, env)
    )

  def mutation(env: Env): Mutation =
    Mutation(
      createIndexUpload = args => IngestResolver.createIndexUpload(args, env),
      finalizeIndexUpload = args => IngestResolver.finalizeIndexUpload(args, env)
    )

  private def viewerQuery: ZQuery[ViewerContext, Throwable, User] =
    ZQuery.fromZIO(ZIO.service[ViewerContext]).map { ctx =>
      ctx.identity match {
        case RequestIdentity.Human(session) => User(session.gheLogin)
        case RequestIdentity.Bearer(_)      => User("ci")
        case RequestIdentity.Anonymous      => User("anonymous")
      }
    }

  /** `symbol(text)`: a bare lookup by the raw SCIP string, with no originating snapshot —
    * resolution therefore only ever reaches step 3 (exact) or step 4 (approximate); step 1
    * (local to a referencing snapshot) does not apply with no snapshot to be local *to*.
    * The owning repo for a sentinel-package hash is unknowable here (there is no
    * occurrence to have found it in), so this only ever resolves the non-sentinel,
    * globally-joinable case — which is the only case a standalone symbol string lookup
    * could mean anyway (spec §2, §7 requirement 1: a sentinel symbol is only ever
    * meaningful relative to the snapshot that referenced it).
    */
  private def symbolQuery(
      args: SymbolArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[Symbol]] = {
    import horizon.scip.ScipSymbol

    val hash = ScipSymbol.parse(args.text) match {
      case Right(global: ScipSymbol.Global) if !global.isSentinelPackage =>
        Some(horizon.scip.SymbolKeys.symbolHash(global, horizon.scip.RepoId(0L)))
      case _ => None
    }
    hash match {
      case None       => ZQuery.succeed(None)
      case Some(hash) =>
        env.symbolMetaDataSource
          .query(horizon.api.datasources.SymbolMetaRequest(hash))
          .map(_.map(_ => SymbolResolver.build(SymbolHandle.Global(hash, args.text, None), env)))
    }
  }
}
