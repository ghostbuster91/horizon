package horizon.api

import caliban.schema.Annotations.GQLName
import scodec.bits.ByteVector
import zio.query.ZQuery

import horizon.api.datasources.*
import horizon.db.SnapshotId
import horizon.scip.index.SymbolInformation
import horizon.scip.{Digest128, RepoId, ScipSymbol, SymbolKeys}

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
  * symbol's whole metadata is inside the one document's occurrence blob (notes §7) and
  * never reaches Postgres, while a global symbol's metadata lives there, keyed by the hash
  * computed once in [[SymbolHandle.parseGlobal]].
  *
  * `originatingSnapshot` is carried on construction, not re-asked per field: spec §6's
  * `Symbol.definition` takes no arguments, so "which snapshot is this relative to" has to
  * already be known from *how* the `Symbol` value was reached — the snapshot an
  * `Occurrence` was decoded from, or `None` for the top-level `symbol(text)` query, where
  * step 1 of resolution (a local definition in the referencing snapshot) does not apply.
  */
enum SymbolHandle {
  case Global(hash: Digest128, text: String, originatingSnapshot: Option[SnapshotId])
  case Local(
      info: SymbolInformation,
      siblings: Vector[SymbolInformation],
      repoId: RepoId,
      originatingSnapshot: Option[SnapshotId]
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
      originatingSnapshot: Option[SnapshotId]
  ): SymbolHandle.Global =
    ScipSymbol.parse(rawText) match {
      case Right(global: ScipSymbol.Global) =>
        Global(SymbolKeys.symbolHash(global, repo), rawText, originatingSnapshot)
      case _ =>
        // Unparseable text is treated as global and hashed as plain bytes — the same
        // "safe direction" `OccurrenceBlobContents.isLocal` documents: it ends up
        // unresolvable (no matching `symbol` row) rather than silently merged with
        // something else.
        Global(
          Digest128.sha256(ByteVector.view(rawText.getBytes("UTF-8"))),
          rawText,
          originatingSnapshot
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
        env.definitionDataSource.query(DefinitionRequest(row.id, global.originatingSnapshot))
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
        case Some(row) => SymbolQueries.allExactDefinitions(row.id, env)
      },
      resolution = definitionQ.map(_.map(_.precision)),
      references = args => ReferencesResolver.forGlobal(global, args, env),
      implementations = args => ImplementationsResolver.forGlobal(global, args, env),
      relationships = metaQuery(global, env).flatMap {
        case None      => ZQuery.succeed(Nil)
        case Some(row) => SymbolQueries.relationshipsOf(row.id, global.originatingSnapshot, env)
      }
    )
  }

  private def fromLocal(local: SymbolHandle.Local, env: Env): Symbol = {
    val info = local.info
    Symbol(
      text = info.symbol,
      displayName = ZQuery.succeed(info.displayName),
      kind = ZQuery.succeed(Some(info.kindNum)),
      pkg = ZQuery.succeed(None),
      documentation = ZQuery.succeed(info.documentation.toList),
      signature = ZQuery.succeed(info.signature),
      // A local's own definition *is* the occurrence it was reached from — spec §6 models
      // `Symbol.definition` as "where this is defined," and for a local that question
      // only has an answer by re-walking the document's own occurrences, which
      // `DocumentResolver` already does directly for `Document.definition(line, character)`.
      // Exposed here as empty rather than duplicating that scan for a case no real client
      // hits: locals surface through `Occurrence.symbol`, and a caller already looking at
      // one occurrence does not need `Symbol.definition` to find a different one.
      definition = ZQuery.succeed(None),
      definitions = ZQuery.succeed(Nil),
      resolution = ZQuery.succeed(None),
      references = _ => ZQuery.succeed(ReferenceConnection(0, Nil, Nil, emptyPageInfo)),
      implementations = _ => ZQuery.succeed(LocationConnection(Nil, emptyPageInfo)),
      relationships = ZQuery.succeed(info.relationships.toList.map(counterpart(local, env)))
    )
  }

  private def counterpart(local: SymbolHandle.Local, env: Env)(
      edge: horizon.scip.index.Relationship
  ): Relationship = {
    val handle = local.siblings
      .find(_.symbol == edge.symbol)
      .map(sibling =>
        SymbolHandle.Local(sibling, local.siblings, local.repoId, local.originatingSnapshot)
      )
      .getOrElse(SymbolHandle.parseGlobal(edge.symbol, local.repoId, local.originatingSnapshot))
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
