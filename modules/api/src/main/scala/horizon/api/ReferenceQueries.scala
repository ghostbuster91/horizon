package horizon.api

import cats.effect.IO
import cats.syntax.all.*
import scodec.bits.ByteVector
import zio.query.ZQuery

import horizon.api.datasources.*
import horizon.objects.ObjectUri
import horizon.occurrence.OccurrenceBlob
import horizon.scip.{Digest128, RepoId, ScipSymbol, SymbolKeys}

/** `Symbol.references` (spec §6): the version-stripped `symbol_key` aggregation, grouped
  * from tier-1 postings (cheap, Postgres-only, batched per [[SymbolReferencesDataSource]])
  * with precise `nodes` decoded from tier-2 blobs only for the page actually requested —
  * spec §6's own two deliberate shapes for `ReferenceConnection`.
  *
  * `totalCount` is summed in SQL over every visible posting, not just the current page —
  * spec §5's leak-vector example is exactly this number ("reporting '847 references' to a
  * viewer who may only see three of them is itself a disclosure"), so it is filtered by
  * `repo.visibility <> 'private'` the same as every row it is built from.
  */
object ReferencesResolver {

  def forGlobal(
      global: SymbolHandle.Global,
      args: SymbolReferencesArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, ReferenceConnection] =
    env.symbolMetaDataSource.query(SymbolMetaRequest(global.hash)).flatMap {
      case None       => ZQuery.succeed(empty)
      case Some(meta) =>
        env.symbolReferencesDataSource
          .query(SymbolReferencesRequest(meta.symbolKey, args))
          .flatMap { result =>
            ZQuery.fromZIO(
              Bridge.task(toConnection(env, meta.symbolKey, args, result))(using
                env.resources.ioRuntime
              )
            )
          }
    }

  val empty: ReferenceConnection =
    ReferenceConnection(
      0,
      Nil,
      Nil,
      PageInfo(hasNextPage = false, hasPreviousPage = false, None, None)
    )

  private def toConnection(
      env: Env,
      key: Digest128,
      args: SymbolReferencesArgs,
      result: SymbolReferencesPage
  ): IO[ReferenceConnection] =
    decodeNodes(env, key, result.page).map { nodes =>
      ReferenceConnection(
        totalCount = result.totalCount,
        groups =
          result.page.map(row => FileReferenceGroup(row.org, row.name, row.path, row.refCount)),
        nodes = nodes,
        pageInfo = Pagination.pageInfo(result.page, result.hasMore, args.after)(_.documentId.value)
      )
    }

  /** Tier 2, decoded only for the documents on this one page — "fetched only when a file
    * is opened or a reference group is expanded" (spec §3).
    *
    * A posting is keyed by the version-stripped `symbol_key`, so the blob's raw occurrence
    * text may name any version sharing it; matching therefore re-derives each occurrence's
    * own key (parse + hash, scoped to *its* document's repo, per `SymbolKeys`) rather than
    * comparing raw strings.
    */
  private def decodeNodes(
      env: Env,
      key: Digest128,
      page: List[ReferencePostingRow]
  ): IO[List[Location]] =
    page.flatTraverse { row =>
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
          } yield decoded.occurrences.toList.flatMap { occurrence =>
            // The defining occurrence is not a reference to the symbol, so it is no more a
            // part of `nodes` than it is of the posting's `ref_count` (§3): `groups` and
            // `nodes` are the same postings seen through the two storage tiers, and they
            // would contradict each other in a file that defines the symbol otherwise.
            // `Symbol.definition` is the field that returns it.
            Option.when(
              !occurrence.isDefinition && occurrenceKey(occurrence.symbol, row.repoId) == key
            ) {
              Location(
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
                Some(row.ref)
              )
            }
          }
      }
    }

  private def occurrenceKey(rawText: String, repo: RepoId): Digest128 =
    ScipSymbol.parse(rawText) match {
      case Right(global: ScipSymbol.Global) => SymbolKeys.symbolKey(global, repo)
      case _                                => Digest128.sha256(ByteVector.view(rawText.getBytes("UTF-8")))
    }
}

/** `Symbol.implementations` (spec §6): "what implements this" reads `symbol_relationship`
  * backwards — `to_symbol_id = X` with the `is_implementation` bit set — deduplicated
  * across every ready, visible snapshot the edge was recorded in (batched per
  * [[SymbolImplementationsDataSource]]), then each implementor resolved to its best
  * definition the same way `Symbol.definition` is (the "exact" step, via
  * [[Env.definitionDataSource]], so a page of implementors batches exactly like a
  * document's occurrences do).
  */
object ImplementationsResolver {

  def forGlobal(
      global: SymbolHandle.Global,
      args: ImplementationsArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, LocationConnection] =
    env.symbolMetaDataSource.query(SymbolMetaRequest(global.hash)).flatMap {
      case None       => ZQuery.succeed(LocationConnection(Nil, emptyPageInfo))
      case Some(meta) =>
        env.symbolImplementationsDataSource
          .query(SymbolImplementationsRequest(meta.id, args))
          .flatMap { result =>
            ZQuery
              .foreach(result.page)(id =>
                env.definitionDataSource
                  .query(DefinitionRequest(id, fromSnapshot = None))
                  .flatMap(LocationBuilder.ofResolved(_, env))
              )
              .map { locations =>
                LocationConnection(
                  locations.flatten,
                  Pagination.pageInfo(result.page, result.hasMore, args.after)(_.value)
                )
              }
          }
    }

  private val emptyPageInfo = PageInfo(hasNextPage = false, hasPreviousPage = false, None, None)
}
