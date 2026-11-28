package horizon.api

import cats.effect.IO
import skunk.codec.all.*
import skunk.implicits.*
import zio.query.ZQuery

import horizon.api.datasources.*
import horizon.db.*
import horizon.scip.Digest128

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
          Location(
            meta.org,
            meta.name,
            meta.path,
            Range(v.startLine, v.startCharacter, v.endLine, v.endCharacter)
          )
        })
    }

  def ofDocument(
      documentId: DocumentId,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[DocumentMetaRow]] =
    env.documentMetaDataSource.query(DocumentMetaRequest(documentId))
}

/** The SQL behind `Symbol.definitions`, `.relationships` and `.implementations` — spec
  * §6's cross-repository questions that are not snapshot-relative resolution (step 1 does
  * not apply, so `horizon.resolution.DefinitionResolution` does not either), each filtered
  * to `repo.visibility <> 'private'` in the join per spec §5's "filtering happens in SQL."
  *
  * Plain lists, capped defensively (spec §6 does not paginate them, but "no unbounded
  * list" is an operational rule regardless of whether the schema shape asked for a
  * connection).
  */
object SymbolQueries {

  def allExactDefinitions(
      symbolId: SymbolId,
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[Location]] =
    ZQuery
      .fromZIO(Bridge.task(fetchDefinitions(env, symbolId))(using env.resources.ioRuntime))
      .flatMap(rows =>
        ZQuery
          .foreach(rows) { row =>
            LocationBuilder
              .ofDocument(row.documentId, env)
              .map(_.map { meta =>
                Location(meta.org, meta.name, meta.path, Range(row.sl, row.sc, row.el, row.ec))
              })
          }
          .map(_.flatten)
      )

  def relationshipsOf(
      symbolId: SymbolId,
      originatingSnapshot: Option[horizon.db.SnapshotId],
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[Relationship]] =
    ZQuery
      .fromZIO(Bridge.task(fetchRelationships(env, symbolId))(using env.resources.ioRuntime))
      .map { rows =>
        rows.map { row =>
          val (isRef, isImpl, isTypeDef, isDef) = unpackFlags(row.flags)
          Relationship(
            symbol = ZQuery.succeed(
              SymbolResolver
                .build(SymbolHandle.Global(row.hash, row.text, originatingSnapshot), env)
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

  private final case class DefinitionRow(
      documentId: DocumentId,
      sl: Int,
      sc: Int,
      el: Int,
      ec: Int
  )

  private def fetchDefinitions(env: Env, symbolId: SymbolId): IO[List[DefinitionRow]] =
    env.resources.pool.use(session => session.execute(Statements.allDefinitions)(symbolId))

  private final case class RelationshipRow(hash: Digest128, text: String, flags: Int)

  private def fetchRelationships(env: Env, symbolId: SymbolId): IO[List[RelationshipRow]] =
    env.resources.pool.use(session => session.execute(Statements.relationships)(symbolId))

  private object Statements {
    private val definitionDecoder: skunk.Decoder[DefinitionRow] =
      (Codecs.documentId *: int4 *: int4 *: int4 *: int4).map { case (document, sl, sc, el, ec) =>
        DefinitionRow(document, sl, sc, el, ec)
      }

    // `ListCap` is baked in as a literal rather than a bind parameter: it is this
    // module's own defensive cap, not a value a caller supplies, and skunk's `sql`
    // interpolator treats every `$hole` as a parameter to encode, not text to splice.
    val allDefinitions: skunk.Query[SymbolId, DefinitionRow] =
      sql"""SELECT d.document_id, d.sl, d.sc, d.el, d.ec
              FROM definition d
              JOIN snapshot s ON s.id = d.snapshot_id
              JOIN repo r ON r.id = s.repo_id
             WHERE d.symbol_id = ${Codecs.symbolId}
               AND s.status = 'ready' AND r.visibility <> 'private'
             ORDER BY d.snapshot_id, d.document_id
             LIMIT 200""".query(definitionDecoder)

    val relationships: skunk.Query[SymbolId, RelationshipRow] =
      sql"""SELECT sym.symbol_hash, sym.symbol_text, bit_or(sr.flags)::int
              FROM symbol_relationship sr
              JOIN symbol sym ON sym.id = sr.to_symbol_id
              JOIN snapshot s ON s.id = sr.snapshot_id
              JOIN repo r ON r.id = s.repo_id
             WHERE sr.from_symbol_id = ${Codecs.symbolId}
               AND s.status = 'ready' AND r.visibility <> 'private'
             GROUP BY sym.id, sym.symbol_hash, sym.symbol_text
             LIMIT 200"""
        .query(Codecs.digest128 *: text *: int4)
        .map { case (hash, text, flags) => RelationshipRow(hash, text, flags) }
  }
}
