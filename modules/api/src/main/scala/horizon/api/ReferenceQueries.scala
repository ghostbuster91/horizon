package horizon.api

import cats.effect.IO
import cats.effect.implicits.*
import scodec.bits.ByteVector
import zio.query.ZQuery

import horizon.api.datasources.*
import horizon.objects.ObjectUri
import horizon.occurrence.OccurrenceBlob
import horizon.scip.{Digest128, RepoId, ScipSymbol, SymbolKeys}

/** `Symbol.references` (spec §6): the version-stripped `symbol_key` aggregation, grouped
  * from tier-1 postings (cheap, Postgres-only, batched per [[SymbolReferencesDataSource]])
  * with precise `nodes` decoded lazily from tier-2 blobs *only* when the query actually
  * selects `nodes` — spec §3 & §6's two-tier design.
  */
object ReferencesResolver {

  private val BlobFetchConcurrency: Int = 8

  def forGlobal(
      global: SymbolHandle.Global,
      args: SymbolReferencesArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, ReferenceConnection] =
    scopeFilterFor(args.scope, global.origin) match {
      case None        => ZQuery.succeed(empty)
      case Some(scope) =>
        (env.symbolMetaDataSource.query(SymbolMetaRequest(global.hash)) <*> ViewerContext.access)
          .flatMap {
            case (None, _)            => ZQuery.succeed(empty)
            case (Some(meta), access) =>
              env.symbolReferencesDataSource
                .query(
                  SymbolReferencesRequest(
                    meta.symbolKey,
                    args.first,
                    args.after,
                    scope,
                    access,
                    args.excludeRepository.flatMap(r => ExcludedRepository.of(r.owner, r.name))
                  )
                )
                .map(result => toConnection(env, args, result))
          }
    }

  private def scopeFilterFor(
      scope: Option[GqlReferenceScope],
      origin: Option[SymbolOrigin]
  ): Option[ReferenceScopeFilter] =
    scope match {
      case None | Some(GqlReferenceScope.GLOBAL) => Some(ReferenceScopeFilter.Global)
      case Some(GqlReferenceScope.ORGANIZATION)  =>
        origin.map(o => ReferenceScopeFilter.Organization(o.repoOrg))
      case Some(GqlReferenceScope.REPOSITORY) =>
        origin.map(o => ReferenceScopeFilter.Snapshot(o.snapshotId))
      case Some(GqlReferenceScope.DOCUMENT) =>
        origin.flatMap(_.documentId).map(ReferenceScopeFilter.Document(_))
    }

  val empty: ReferenceConnection =
    ReferenceConnection(
      0,
      Nil,
      ZQuery.succeed(Nil),
      PageInfo(hasNextPage = false, hasPreviousPage = false, None, None)
    )

  private def toConnection(
      env: Env,
      args: SymbolReferencesArgs,
      result: SymbolReferencesPage
  ): ReferenceConnection =
    ReferenceConnection(
      totalCount = result.totalCount,
      groups =
        result.page.map(row => FileReferenceGroup(row.org, row.name, row.path, row.refCount)),
      // Lazy ZQuery: querying `{ totalCount groups { ... } }` never touches object storage.
      nodes = ZQuery.fromZIO(
        Bridge.task(decodeNodes(env, result.names, result.page))(using env.resources.runner)
      ),
      pageInfo = Pagination.pageInfo(result.page, result.hasMore, args.after)(_.documentId.value)
    )

  /** Tier 2, decoded only for the documents on this one page and only when `nodes` is
    * selected — fetched concurrently with bounded parallelism.
    *
    * A posting is keyed by the version-stripped `symbol_key`, so the blob's raw occurrence
    * text may name any version sharing it; matching therefore re-derives each occurrence's
    * own key (parse + hash, scoped to *its* document's repo, per `SymbolKeys`) rather than
    * comparing raw strings. `names` is every key the postings were read under (ADR 0051):
    * an occurrence of the same symbol under another name of its package is one of these
    * references too. Where two builds share a source, both of their symbols sit on one
    * range, which is one location.
    */
  private def decodeNodes(
      env: Env,
      names: Set[Digest128],
      page: List[ReferencePostingRow]
  ): IO[List[Location]] =
    page
      .parTraverseN(BlobFetchConcurrency) { row =>
        row.blobUri match {
          case None      => IO.pure(Nil)
          case Some(uri) =>
            for {
              parsed <- IO.fromEither(
                          ObjectUri
                            .parse(uri)
                            .left
                            .map(e => IllegalStateException(e.message))
                        )
              bytes   <- env.resources.objects.get(parsed)
              decoded <- IO.fromEither(
                           OccurrenceBlob
                             .decode(bytes)
                             .left
                             .map(e => IllegalStateException(e.toString))
                         )
            } yield decoded.occurrences.toList
              // The defining occurrence is not a reference to the symbol, so it is no more a
              // part of `nodes` than it is of the posting's `ref_count` (§3): `groups` and
              // `nodes` are the same postings seen through the two storage tiers, and they
              // would contradict each other in a file that defines the symbol otherwise.
              // `Symbol.definition` is the field that returns it.
              .filter(occurrence =>
                !occurrence.isDefinition &&
                  names.contains(occurrenceKey(occurrence.symbol, row.repoId))
              )
              .distinctBy(_.range)
              .map { occurrence =>
                env.resources.links.location(
                  row.org,
                  row.name,
                  row.path,
                  Range(
                    occurrence.range.startLine,
                    occurrence.range.startCharacter,
                    occurrence.range.endLine,
                    occurrence.range.endCharacter
                  ),
                  row.commitSha,
                  Some(row.ref),
                  row.tracked
                )
              }
        }
      }
      .map(_.flatten)

  private def occurrenceKey(rawText: String, repo: RepoId): Digest128 =
    ScipSymbol.parse(rawText) match {
      case Right(global: ScipSymbol.Global) => SymbolKeys.symbolKey(global, repo)
      case _                                => Digest128.sha256(ByteVector.view(rawText.getBytes("UTF-8")))
    }
}

/** `Symbol.implementations` (spec §6): transitive type-hierarchy walk over
  * `symbol_relationship` (`is_implementation` bit) across versions via `symbol_key`
  * (batched via [[SymbolImplementationsDataSource]]), then each implementor resolved to
  * its best definition via [[Env.definitionDataSource]].
  */
object ImplementationsResolver {

  def forGlobal(
      global: SymbolHandle.Global,
      args: ImplementationsArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, LocationConnection] =
    (env.symbolMetaDataSource.query(SymbolMetaRequest(global.hash)) <*> ViewerContext.access)
      .flatMap {
        case (None, _)            => ZQuery.succeed(LocationConnection(Nil, emptyPageInfo))
        case (Some(meta), access) =>
          env.symbolImplementationsDataSource
            .query(SymbolImplementationsRequest(meta.symbolKey, args, access))
            .flatMap { result =>
              ZQuery
                .foreach(result.page)(impl =>
                  env.definitionDataSource
                    .query(
                      DefinitionRequest(impl.symbolId, fromSnapshot = impl.fromSnapshot, access)
                    )
                    .flatMap(LocationBuilder.ofResolved(_, env))
                )
                .map { locations =>
                  LocationConnection(
                    locations.flatten,
                    Pagination.pageInfo(result.page, result.hasMore, args.after)(_.symbolId.value)
                  )
                }
            }
      }

  private val emptyPageInfo = PageInfo(hasNextPage = false, hasPreviousPage = false, None, None)
}
