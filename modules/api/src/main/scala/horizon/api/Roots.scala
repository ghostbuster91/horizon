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
    searchText: SearchTextArgs => ZQuery[ViewerContext, Throwable, TextSearchResult],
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
    isIndexed: IsIndexedArgs => ZQuery[ViewerContext, Throwable, Boolean],
    unindexedArtifacts: UnindexedArtifactsArgs => ZQuery[
      ViewerContext,
      Throwable,
      List[UnindexedArtifact]
    ],
    approvedArtifacts: ZQuery[ViewerContext, Throwable, List[ApprovedArtifact]],
    // An artifact indexer's: the approvals it has still to look for the other builds of
    // (ADR 0052).
    unexpandedArtifactApprovals: ZQuery[ViewerContext, Throwable, List[UnexpandedArtifact]]
)

/** Spec §6's ingest control plane mutations — the only two fields in this schema that
  * need to know *who is asking* (CI's bearer credential), which is why `Mutation`'s `R` is
  * `ViewerContext` and `Query`'s effectively is not (every other field ignores it).
  */
final case class Mutation(
    createIndexUpload: CreateIndexUploadArgs => ZQuery[ViewerContext, Throwable, IndexUpload],
    finalizeIndexUpload: FinalizeIndexUploadArgs => ZQuery[ViewerContext, Throwable, IngestJob],
    // A tag's job, or the default branch's, without an index (ADR 0050).
    markRelease: MarkReleaseArgs => ZQuery[ViewerContext, Throwable, Boolean],
    // An admin's (ADR 0037).
    approveArtifact: ArtifactArgs => ZQuery[ViewerContext, Throwable, Boolean],
    revokeArtifactApproval: ArtifactArgs => ZQuery[ViewerContext, Throwable, Boolean],
    retryArtifactIndex: ArtifactVersionArgs => ZQuery[ViewerContext, Throwable, Boolean],
    // An artifact indexer's.
    claimArtifactIndex: ZQuery[ViewerContext, Throwable, Option[ArtifactIndexClaim]],
    expandArtifactApproval: ExpandArtifactApprovalArgs => ZQuery[ViewerContext, Throwable, Int],
    createArtifactIndexUpload: CreateArtifactIndexUploadArgs => ZQuery[
      ViewerContext,
      Throwable,
      IndexUpload
    ],
    finalizeArtifactIndexUpload: FinalizeArtifactIndexUploadArgs => ZQuery[
      ViewerContext,
      Throwable,
      ArtifactIndexUploaded
    ],
    failArtifactIndex: FailArtifactIndexArgs => ZQuery[ViewerContext, Throwable, Boolean]
)

object Roots {

  def query(env: Env): Query =
    Query(
      viewer = viewerQuery,
      repository = args => RepositoryResolver.repository(args, env),
      repositories = args => RepositoryResolver.repositories(args, env),
      symbol = args => symbolQuery(args, env),
      searchSymbols = args => SymbolSearch.search(args, env),
      searchText = args => TextSearch.search(args, env),
      unprovidedPackages = args => PackageResolver.unprovidedPackages(args, env),
      packageDependents = args => DependentsResolver.packageDependents(args, env),
      ingestJob = args => IngestResolver.ingestJob(args, env),
      isIndexed = args => IngestResolver.isIndexed(args, env),
      unindexedArtifacts = args => ArtifactResolver.unindexed(args, env),
      approvedArtifacts = ArtifactResolver.approved(env),
      unexpandedArtifactApprovals = ArtifactResolver.unexpanded(env)
    )

  def mutation(env: Env): Mutation =
    Mutation(
      createIndexUpload = args => IngestResolver.createIndexUpload(args, env),
      finalizeIndexUpload = args => IngestResolver.finalizeIndexUpload(args, env),
      markRelease = args => IngestResolver.markRelease(args, env),
      approveArtifact = args => ArtifactResolver.approve(args, env),
      revokeArtifactApproval = args => ArtifactResolver.revoke(args, env),
      retryArtifactIndex = args => ArtifactResolver.retry(args, env),
      claimArtifactIndex = ArtifactResolver.claim(env),
      expandArtifactApproval = args => ArtifactResolver.expand(args, env),
      createArtifactIndexUpload = args => ArtifactResolver.createUpload(args, env),
      finalizeArtifactIndexUpload = args => ArtifactResolver.finalizeUpload(args, env),
      failArtifactIndex = args => ArtifactResolver.fail(args, env)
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
    * globally-joinable case (spec §2, §7 requirement 1: a sentinel symbol is only ever
    * meaningful relative to the snapshot that referenced it). A package of unknown version
    * is hashed with its repository too (`ScipSymbol.Global.isRepoScoped`), and is just as
    * unreachable from its string alone.
    *
    * `symbol(text, in)` names the repository (ADR 0053), and is then what a position in
    * one of its files is: the snapshot `in` names is the symbol's origin, so its definition
    * there wins (step 1), its relationships are that snapshot's, and a repository-scoped
    * symbol is hashed with the repository and found. A repository or a revision the viewer
    * cannot read answers null, as a symbol they cannot read does.
    */
  private def symbolQuery(
      args: SymbolArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[Symbol]] =
    args.in match {
      case None =>
        ScipSymbol.parse(args.text) match {
          case Right(global: ScipSymbol.Global) if !global.isRepoScoped =>
            visibleSymbol(
              SymbolHandle.Global(SymbolKeys.symbolHash(global, RepoId(0L)), args.text, None),
              env
            )
          case _ => ZQuery.succeed(None)
        }
      case Some(in) =>
        ScipSymbol.parse(args.text) match {
          case Right(global: ScipSymbol.Global) =>
            RepositoryResolver.snapshotAt(in.owner, in.name, in.revision, env).flatMap {
              case None           => ZQuery.succeed(None)
              case Some(snapshot) =>
                val origin = SymbolOrigin(snapshot.id, snapshot.repoId, snapshot.repoOrg, None)
                visibleSymbol(
                  SymbolHandle.Global(
                    SymbolKeys.symbolHash(global, snapshot.repoId),
                    args.text,
                    Some(origin)
                  ),
                  env
                )
            }
          // A `local N` means something inside one document only (notes §7).
          case _ => ZQuery.succeed(None)
        }
    }

  /** Spec §5: never confirm the existence of a symbol that lives exclusively in snapshots
    * the viewer cannot read, or that are not ready.
    */
  private def visibleSymbol(
      handle: SymbolHandle.Global,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[Symbol]] =
    ViewerContext.access.flatMap { access =>
      ZQuery
        .fromZIO(Bridge.task(isVisibleSymbol(env, access, handle.hash))(using env.resources.runner))
        .map(Option.when(_)(SymbolResolver.build(handle, env)))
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
                   ${SymbolVisibility.defined("sym")}
                   OR ${SymbolVisibility.referenced("sym")}
                 )
            )"""
        .query(bool)
  }
}
