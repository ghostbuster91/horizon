package horizon.api

import zio.query.ZQuery

import horizon.api.datasources.*
import horizon.db.*

/** Converts a resolved definition (or a bare document id) into the `Location` spec §6
  * shows on `Symbol.definition` — resolving the repo owner/name and document path through
  * [[DocumentMetaDataSource]], batched the same as everything else here.
  */
object LocationBuilder {

  def ofResolved(
      view: Option[ResolvedDefinitionView],
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[Location]] =
    view match {
      case None    => ZQuery.succeed(None)
      case Some(v) =>
        ofDocument(v.documentId, env).map(_.map { meta =>
          env.resources.links.location(
            meta.org,
            meta.name,
            meta.path,
            Range(v.startLine, v.startCharacter, v.endLine, v.endCharacter),
            meta.commitSha,
            Some(meta.ref),
            meta.tracked
          )
        })
    }

  def ofDocument(
      documentId: DocumentId,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[DocumentMetaRow]] =
    env.documentMetaDataSource.query(DocumentMetaRequest(documentId))
}

/** `Symbol.definitions`, `.relationships` and `.implementations` — spec §6's
  * cross-repository questions that are not snapshot-relative resolution (step 1 does not
  * apply, so `horizon.resolution.DefinitionResolution` does not either). Each goes through
  * a batched [[horizon.api.datasources.DataSource]] (see `SymbolDefinitionsDataSource` /
  * `SymbolRelationshipsDataSource`) so that resolving these fields on many `Symbol`s in one
  * GraphQL response — e.g. every occurrence in a document view — produces one `IN (...)`
  * query, not one query per symbol.
  *
  * Plain lists, capped defensively (spec §6 does not paginate them, but "no unbounded
  * list" is an operational rule regardless of whether the schema shape asked for a
  * connection).
  */
object SymbolQueries {

  def allDefinitions(
      symbolKey: horizon.scip.Digest128,
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[Location]] =
    ViewerContext.access
      .flatMap(access =>
        env.symbolDefinitionsDataSource.query(SymbolDefinitionsRequest(symbolKey, access))
      )
      .flatMap(rows =>
        ZQuery
          .foreach(rows) { row =>
            LocationBuilder
              .ofDocument(row.documentId, env)
              .map(_.map { meta =>
                env.resources.links.location(
                  meta.org,
                  meta.name,
                  meta.path,
                  Range(row.sl, row.sc, row.el, row.ec),
                  meta.commitSha,
                  Some(meta.ref),
                  meta.tracked
                )
              })
          }
          .map(_.flatten)
      )

  def relationshipsOf(
      symbolId: SymbolId,
      origin: Option[SymbolOrigin],
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[Relationship]] =
    ViewerContext.access
      .flatMap(access =>
        env.symbolRelationshipsDataSource
          .query(SymbolRelationshipsRequest(symbolId, origin.map(_.snapshotId), access))
      )
      .map { rows =>
        rows.map { row =>
          val (isRef, isImpl, isTypeDef, isDef) = unpackFlags(row.flags)
          Relationship(
            symbol = ZQuery.succeed(
              SymbolResolver
                .build(SymbolHandle.Global(row.hash, row.text, origin), env)
            ),
            isReference = isRef,
            isImplementation = isImpl,
            isTypeDefinition = isTypeDef,
            isDefinition = isDef
          )
        }
      }

  private def unpackFlags(flags: Int): (Boolean, Boolean, Boolean, Boolean) =
    ((flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0, (flags & 8) != 0)
}
