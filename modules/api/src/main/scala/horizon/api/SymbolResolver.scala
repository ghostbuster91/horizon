package horizon.api

import caliban.schema.Annotations.GQLName
import scodec.bits.ByteVector
import zio.query.ZQuery

import horizon.api.datasources.*
import horizon.db.{DocumentId, SnapshotId}
import horizon.occurrence.OccurrenceBlobContents
import horizon.scip.index.SymbolInformation
import horizon.scip.{Digest128, RepoId, ScipSymbol, SymbolKeys}

/** Where a `Symbol` was reached from — threaded from `DocumentResolver` so snapshot-scoped
  * fields (`definition` step 1, `relationships`, and `ReferenceScope` on `references`)
  * know the originating snapshot, repository, organization, and document without re-asking
  * on every field.
  */
final case class SymbolOrigin(
    snapshotId: SnapshotId,
    repoId: RepoId,
    repoOrg: String,
    documentId: Option[DocumentId]
)

/** Spec §6's `Symbol` type. Every field beyond `text` is a `ZQuery`, even ones this
  * process may already hold the answer to, because Caliban only runs the `ZQuery` of a
  * field the client actually selected — and every one of these resolves through
  * [[Env.symbolMetaDataSource]] or [[Env.definitionDataSource]], so a thousand
  * `Occurrence`s built by [[SymbolResolver.build]] all asking for `displayName`
  * collapse into one batched query (spec §6's named N+1), not a thousand.
  */
final case class Symbol(
    text: String,
    displayName: ZQuery[ViewerContext, Throwable, Option[String]],
    kind: ZQuery[ViewerContext, Throwable, Option[Int]],
    @GQLName("package") pkg: ZQuery[ViewerContext, Throwable, Option[Package]],
    documentation: ZQuery[ViewerContext, Throwable, List[String]],
    signature: ZQuery[ViewerContext, Throwable, Option[String]],
    definition: ZQuery[ViewerContext, Throwable, Option[Location]],
    definitions: ZQuery[ViewerContext, Throwable, List[Location]],
    resolution: ZQuery[ViewerContext, Throwable, Option[GqlResolutionPrecision]],
    references: SymbolReferencesArgs => ZQuery[ViewerContext, Throwable, ReferenceConnection],
    implementations: ImplementationsArgs => ZQuery[ViewerContext, Throwable, LocationConnection],
    relationships: ZQuery[ViewerContext, Throwable, List[Relationship]]
)

/** What an occurrence's (or a relationship edge's) raw symbol string turns out to mean.
  *
  * Two cases because spec §2's two symbol kinds are genuinely different data: a `local N`
  * symbol's whole metadata and occurrences live inside the one document's occurrence blob
  * (notes §7) and never reach Postgres, while a global symbol's metadata lives there,
  * keyed by the hash computed once in [[SymbolHandle.parseGlobal]].
  */
enum SymbolHandle {
  case Global(hash: Digest128, text: String, origin: Option[SymbolOrigin])
  case Local(
      info: SymbolInformation,
      document: DocumentHandle,
      contents: OccurrenceBlobContents
  )
}

object SymbolHandle {

  /** `repo` is only consulted for a sentinel-package symbol's hash (spec §2) — a required
    * parameter rather than an `Option`, so there is no overload that forgets it, matching
    * `SymbolKeys.symbolHash`'s own choice.
    */
  def parseGlobal(
      rawText: String,
      repo: RepoId,
      origin: Option[SymbolOrigin]
  ): SymbolHandle.Global =
    ScipSymbol.parse(rawText) match {
      case Right(global: ScipSymbol.Global) =>
        Global(SymbolKeys.symbolHash(global, repo), rawText, origin)
      case _ =>
        // Unparseable text is treated as global and hashed as plain bytes — the same
        // "safe direction" `OccurrenceBlobContents.isLocal` documents: it ends up
        // unresolvable (no matching `symbol` row) rather than silently merged with
        // something else.
        Global(
          Digest128.sha256(ByteVector.view(rawText.getBytes("UTF-8"))),
          rawText,
          origin
        )
    }
}

object SymbolResolver {

  def build(handle: SymbolHandle, env: Env): Symbol = handle match {
    case local: SymbolHandle.Local   => fromLocal(local, env)
    case global: SymbolHandle.Global => fromGlobal(global, env)
  }

  private def metaQuery(
      global: SymbolHandle.Global,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[SymbolMetaRow]] =
    env.symbolMetaDataSource.query(SymbolMetaRequest(global.hash))

  private def definitionQuery(
      global: SymbolHandle.Global,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[ResolvedDefinitionView]] =
    metaQuery(global, env).flatMap {
      case None      => ZQuery.succeed(None)
      case Some(row) =>
        ViewerContext.access.flatMap(access =>
          env.definitionDataSource.query(
            DefinitionRequest(row.id, global.origin.map(_.snapshotId), access)
          )
        )
    }

  private def fromGlobal(global: SymbolHandle.Global, env: Env): Symbol = {
    val definitionQ = definitionQuery(global, env)
    Symbol(
      text = global.text,
      displayName = metaQuery(global, env).map(_.flatMap(_.displayName)),
      kind = metaQuery(global, env).map(_.flatMap(_.kindNum)),
      pkg = metaQuery(global, env).map(_.map(row => Package(row.pkgName, row.pkgVersion))),
      documentation = definitionQ.map(_.fold(List.empty[String])(_.documentation.toList)),
      signature = definitionQ.map(_.flatMap(_.signatureText)),
      definition = definitionQ.flatMap(LocationBuilder.ofResolved(_, env)),
      definitions = metaQuery(global, env).flatMap {
        case None      => ZQuery.succeed(Nil)
        case Some(row) => SymbolQueries.allDefinitions(row.symbolKey, env)
      },
      resolution = definitionQ.map(_.map(_.precision)),
      references = args => ReferencesResolver.forGlobal(global, args, env),
      implementations = args => ImplementationsResolver.forGlobal(global, args, env),
      relationships = metaQuery(global, env).flatMap {
        case None      => ZQuery.succeed(Nil)
        case Some(row) => relationshipsQuery(row, global.origin, definitionQ, env)
      }
    )
  }

  /** What a symbol implements, overrides or refers to, as one snapshot says it (ADR 0053).
    *
    * Reached from a snapshot, that snapshot. Named by its string alone, the snapshot its
    * `definition` resolved to, under the symbol found there: the signature and the
    * documentation are that definition's, and the relationships have to be the same
    * code's. Adding up every snapshot's instead blends what a pull request, another
    * version, or another repository that states the same coordinates says of the symbol.
    *
    * Only a symbol that resolves nowhere is still answered from every snapshot the viewer
    * can read: nothing defines it, so all there is to read is what the indexes that
    * reference it state about it (`external_symbols`, ADR 0045).
    */
  private def relationshipsQuery(
      row: SymbolMetaRow,
      origin: Option[SymbolOrigin],
      definition: ZQuery[ViewerContext, Throwable, Option[ResolvedDefinitionView]],
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[Relationship]] =
    origin match {
      case Some(_) => SymbolQueries.relationshipsOf(row.id, origin, env)
      case None    =>
        definition.flatMap {
          case None        => SymbolQueries.relationshipsOf(row.id, None, env)
          case Some(found) =>
            SymbolQueries.relationshipsOf(
              found.symbolId,
              Some(SymbolOrigin(found.snapshotId, found.repoId, found.repoOrg, None)),
              env
            )
        }
    }

  private def fromLocal(local: SymbolHandle.Local, env: Env): Symbol = {
    val info = local.info
    val doc  = local.document
    val all  = local.contents.occurrences.filter(_.symbol == info.symbol)

    def toLocation(occ: horizon.scip.index.ScipOccurrence): Location =
      env.resources.links.location(
        doc.repoOrg,
        doc.repoName,
        doc.relativePath,
        Range(
          occ.range.startLine,
          occ.range.startCharacter,
          occ.range.endLine,
          occ.range.endCharacter
        ),
        doc.commitSha,
        Some(doc.ref),
        doc.tracked
      )

    val localDefs = all.filter(_.isDefinition).map(toLocation).toList
    val localRefs = all.filterNot(_.isDefinition).map(toLocation).toList
    val groups    =
      if localRefs.isEmpty then Nil
      else List(FileReferenceGroup(doc.repoOrg, doc.repoName, doc.relativePath, localRefs.size))

    Symbol(
      text = info.symbol,
      displayName = ZQuery.succeed(info.displayName),
      kind = ZQuery.succeed(if info.kindNum == 0 then None else Some(info.kindNum)),
      pkg = ZQuery.succeed(None),
      documentation = ZQuery.succeed(info.documentation.toList),
      signature = ZQuery.succeed(info.signature),
      definition = ZQuery.succeed(localDefs.headOption),
      definitions = ZQuery.succeed(localDefs),
      resolution = ZQuery.succeed(localDefs.headOption.map(_ => GqlResolutionPrecision.EXACT)),
      references = _ =>
        ZQuery.succeed(
          ReferenceConnection(
            totalCount = localRefs.size,
            groups = groups,
            nodes = ZQuery.succeed(localRefs),
            pageInfo = emptyPageInfo
          )
        ),
      implementations = _ => ZQuery.succeed(LocationConnection(Nil, emptyPageInfo)),
      relationships = ZQuery.succeed(info.relationships.toList.map(counterpart(local, env)))
    )
  }

  private def counterpart(local: SymbolHandle.Local, env: Env)(
      edge: horizon.scip.index.Relationship
  ): Relationship = {
    val doc    = local.document
    val origin = Some(SymbolOrigin(doc.snapshotId, doc.repoId, doc.repoOrg, Some(doc.documentId)))
    val handle = ScipSymbol.parse(edge.symbol) match {
      case Right(_: ScipSymbol.Local) =>
        val sibling = local.contents.localSymbols
          .find(_.symbol == edge.symbol)
          .getOrElse(
            SymbolInformation(edge.symbol, 0, None, Vector.empty, None, None, Vector.empty)
          )
        SymbolHandle.Local(sibling, doc, local.contents)
      case _ => SymbolHandle.parseGlobal(edge.symbol, doc.repoId, origin)
    }
    Relationship(
      symbol = ZQuery.succeed(build(handle, env)),
      isReference = edge.isReference,
      isImplementation = edge.isImplementation,
      isTypeDefinition = edge.isTypeDefinition,
      isDefinition = edge.isDefinition
    )
  }

  private val emptyPageInfo = PageInfo(hasNextPage = false, hasPreviousPage = false, None, None)
}
