package horizon.api

import cats.effect.IO
import skunk.codec.all.*
import skunk.implicits.*
import zio.ZIO
import zio.query.ZQuery

import horizon.db.Codecs
import horizon.scip.{Digest128, RepoId, ScipSymbol, SymbolKeys}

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
    packageDependents: PackageDependentsArgs => ZQuery[
      ViewerContext,
      Throwable,
      PackageDependentConnection
    ],
    ingestJob: IngestJobArgs => ZQuery[ViewerContext, Throwable, Option[IngestJob]],
    isIndexed: IsIndexedArgs => ZQuery[ViewerContext, Throwable, Boolean]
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
      packageDependents = args => DependentsResolver.packageDependents(args, env),
      ingestJob = args => IngestResolver.ingestJob(args, env),
      isIndexed = args => IngestResolver.isIndexed(args, env)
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
    val hash = ScipSymbol.parse(args.text) match {
      case Right(global: ScipSymbol.Global) if !global.isSentinelPackage =>
        Some(SymbolKeys.symbolHash(global, RepoId(0L)))
      case _ => None
    }
    hash match {
      case None       => ZQuery.succeed(None)
      case Some(hash) =>
        // Spec §5: never confirm the existence of a symbol that lives exclusively in
        // snapshots the viewer cannot read, or that are not ready.
        ViewerContext.access.flatMap { access =>
          ZQuery
            .fromZIO(
              Bridge.task(isVisibleSymbol(env, access, hash))(using env.resources.runner)
            )
            .map {
              case true =>
                Some(SymbolResolver.build(SymbolHandle.Global(hash, args.text, None), env))
              case false => None
            }
        }
    }
  }

  private def isVisibleSymbol(env: Env, access: RepoAccess, hash: Digest128): IO[Boolean] =
    env.resources.pool.use(session =>
      session.unique(SymbolVisibilityStatements.isVisible)((hash, access, access))
    )

  private object SymbolVisibilityStatements {
    val isVisible: skunk.Query[(Digest128, RepoAccess, RepoAccess), Boolean] =
      sql"""SELECT EXISTS (
              SELECT 1
                FROM symbol sym
               WHERE sym.symbol_hash = ${Codecs.digest128}
                 AND (
                   EXISTS (
                     SELECT 1
                       FROM definition d
                       JOIN snapshot s ON s.id = d.snapshot_id
                       JOIN repo r ON r.id = s.repo_id
                      WHERE d.symbol_id = sym.id
                        AND s.status = 'ready'
                        AND ${RepoAccess.visible("r")}
                   )
                   OR EXISTS (
                     SELECT 1
                       FROM symbol_document sd
                       JOIN snapshot s ON s.id = sd.snapshot_id
                       JOIN repo r ON r.id = s.repo_id
                      -- `symbol_document` has no index on `symbol_id` alone; include the
                      -- denormalized `symbol_key` so Postgres probes `symbol_document_by_key`
                      -- instead of sequentially scanning all 16 partitions.
                      WHERE sd.symbol_key = sym.symbol_key
                        AND sd.symbol_id = sym.id
                        AND s.status = 'ready'
                        AND ${RepoAccess.visible("r")}
                   )
                 )
            )"""
        .query(bool)
  }
}
