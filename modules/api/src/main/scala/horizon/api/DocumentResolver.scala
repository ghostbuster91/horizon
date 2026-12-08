package horizon.api

import cats.effect.IO
import zio.query.ZQuery

import horizon.api.datasources.{DocumentBlobRequest, DocumentTextRequest}
import horizon.db.{DocumentId, SnapshotId}
import horizon.occurrence.OccurrenceBlobContents
import horizon.scip.index.ScipOccurrence
import horizon.scip.{RepoId, ScipSymbol}

/** Everything `Document`'s fields need that one `document` row plus its owning
  * repo/snapshot context carries — assembled once by whoever found the row
  * (`SnapshotResolver.document`/`.tree`), then threaded into every field below.
  */
final case class DocumentHandle(
    documentId: DocumentId,
    snapshotId: SnapshotId,
    repoId: RepoId,
    repoOrg: String,
    repoName: String,
    commitSha: String,
    ref: String,
    relativePath: String,
    language: Option[String],
    occurrenceBlobUri: Option[String],
    /** The document's stored source text (ADR 0014); absent when the upload carried none. */
    sourceUri: Option[String],
    /** Whether git tracks the file at the commit (ADR 0046); absent when not known. */
    tracked: Option[Boolean]
)

final case class Document(
    path: String,
    language: Option[String],
    text: ZQuery[ViewerContext, Throwable, String],
    /** True when only this file's definitions are known, not what it refers to: a release
      * ingested before releases kept their occurrences (ADR 0038). `occurrences` then lists
      * the definitions alone.
      */
    definitionsOnly: Boolean,
    /** Whether git tracks the file at the snapshot's commit (ADR 0046). False for a file the
      * build wrote, a generated source: Horizon has its text, and no code host a page for
      * it. Null when the upload did not say, which every snapshot from before did not.
      */
    tracked: Option[Boolean],
    /** The file's page on its repository's code host, null when there is none, as
      * [[Location.hostUrl]] (ADR 0047).
      */
    hostUrl: Option[String],
    occurrences: OccurrencesArgs => ZQuery[ViewerContext, Throwable, List[Occurrence]],
    /** The symbol at a position, resolved as `hover`/`definition`/`references` resolve it,
      * so a client can ask everything about it in one query and tell "nothing here" (null)
      * from "nothing references it" (ADR 0011).
      */
    symbol: PositionArgs => ZQuery[ViewerContext, Throwable, Option[Symbol]],
    hover: PositionArgs => ZQuery[ViewerContext, Throwable, Option[Hover]],
    definition: PositionArgs => ZQuery[ViewerContext, Throwable, List[Location]],
    references: DocumentReferencesArgs => ZQuery[ViewerContext, Throwable, ReferenceConnection],
    implementations: DocumentImplementationsArgs => ZQuery[
      ViewerContext,
      Throwable,
      LocationConnection
    ]
)

final case class Occurrence(
    range: Range,
    symbol: Symbol,
    isDefinition: Boolean,
    enclosingRange: Option[Range]
)

object DocumentResolver {

  def build(handle: DocumentHandle, env: Env): Document =
    Document(
      path = handle.relativePath,
      language = handle.language,
      text = textQuery(handle, env),
      definitionsOnly = handle.occurrenceBlobUri.isEmpty,
      tracked = handle.tracked,
      hostUrl = env.resources.links.hostUrl(
        handle.repoOrg,
        handle.repoName,
        handle.commitSha,
        handle.relativePath,
        handle.tracked,
        None
      ),
      occurrences = args => occurrencesQuery(handle, args, env),
      symbol = args => withSymbolAt(handle, env, args.line, args.character)(ZQuery.succeed(_)),
      hover = args => withSymbolAt(handle, env, args.line, args.character)(hoverOf),
      definition = args =>
        withSymbolAt(handle, env, args.line, args.character)(symbol =>
          symbol.definition.map(_.toList)
        )
          .map(_.getOrElse(Nil)),
      references = args =>
        withSymbolAt(handle, env, args.line, args.character)(symbol =>
          symbol.references(
            SymbolReferencesArgs(args.first, args.after, args.scope, args.excludeRepository)
          )
        ).map(_.getOrElse(ReferencesResolver.empty)),
      implementations = args =>
        withSymbolAt(handle, env, args.line, args.character)(symbol =>
          symbol.implementations(
            ImplementationsArgs(args.first, args.after, args.excludeRepository)
          )
        ).map(
          _.getOrElse(
            LocationConnection(
              Nil,
              PageInfo(hasNextPage = false, hasPreviousPage = false, None, None)
            )
          )
        )
    )

  /** The text `horizon upload` sent with the index (ADR 0014), or empty when it sent none
    * for this file, which the snapshot records as a `missing_source_text` warning.
    */
  private def textQuery(
      handle: DocumentHandle,
      env: Env
  ): ZQuery[ViewerContext, Throwable, String] =
    handle.sourceUri match {
      case None      => ZQuery.succeed("")
      case Some(uri) =>
        ViewerContext.access.flatMap(access =>
          env.documentTextDataSource.query(DocumentTextRequest(uri, access))
        )
    }

  private def blobQuery(
      handle: DocumentHandle,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[OccurrenceBlobContents]] =
    handle.occurrenceBlobUri match {
      case None      => ZQuery.succeed(None)
      case Some(uri) =>
        ViewerContext.access.flatMap(access =>
          env.documentBlobDataSource.query(DocumentBlobRequest(uri, access))
        )
    }

  /** The occurrences on `[startLine, endLine]`. A document with no blob (a `release`
    * ingested before releases kept theirs, ADR 0038) answers with its definitions, which Postgres
    * holds precisely for every snapshot kind, the same fallback [[withSymbolAt]] makes.
    */
  private def occurrencesQuery(
      handle: DocumentHandle,
      args: OccurrencesArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[Occurrence]] = {
    val startLine = args.startLine.getOrElse(0)
    val endLine   = args.endLine.getOrElse(Int.MaxValue)
    blobQuery(handle, env).flatMap {
      case Some(contents) =>
        ZQuery.succeed(
          contents
            .inLines(startLine, endLine)
            .toList
            .map(occ => toOccurrence(handle, env, contents, occ))
        )
      case None =>
        ZQuery
          .fromZIO(
            Bridge.task(definitionsOn(handle, env, startLine, endLine))(using
              env.resources.runner
            )
          )
          .map(_.map { (text, range) =>
            Occurrence(
              range = toRange(range),
              symbol = SymbolResolver
                .build(SymbolHandle.parseGlobal(text, handle.repoId, originOf(handle)), env),
              isDefinition = true,
              enclosingRange = None
            )
          })
    }
  }

  private def originOf(handle: DocumentHandle): Option[SymbolOrigin] =
    Some(SymbolOrigin(handle.snapshotId, handle.repoId, handle.repoOrg, Some(handle.documentId)))

  /** Definitions overlapping `[startLine, endLine]`, in document order. */
  private def definitionsOn(
      handle: DocumentHandle,
      env: Env,
      startLine: Int,
      endLine: Int
  ): IO[List[(String, horizon.scip.index.ScipRange)]] =
    env.resources.pool
      .use(_.execute(DefinitionsAt.onLine)((handle.documentId, endLine, startLine)))
      .map(_.sortBy((_, r) => (r.startLine, r.startCharacter)))

  private def toOccurrence(
      handle: DocumentHandle,
      env: Env,
      contents: OccurrenceBlobContents,
      occurrence: ScipOccurrence
  ): Occurrence =
    Occurrence(
      range = toRange(occurrence.range),
      symbol = symbolOf(handle, env, contents, occurrence.symbol),
      isDefinition = occurrence.isDefinition,
      enclosingRange = occurrence.enclosingRange.map(toRange)
    )

  private def symbolOf(
      handle: DocumentHandle,
      env: Env,
      contents: OccurrenceBlobContents,
      rawText: String
  ): Symbol = {
    val origin    = originOf(handle)
    val handleFor = ScipSymbol.parse(rawText) match {
      case Right(_: ScipSymbol.Local) =>
        val info = contents.localSymbols
          .find(_.symbol == rawText)
          .getOrElse(
            horizon.scip.index.SymbolInformation(
              rawText,
              0,
              None,
              Vector.empty,
              None,
              None,
              Vector.empty
            )
          )
        SymbolHandle.Local(info, handle, contents)
      case _ => SymbolHandle.parseGlobal(rawText, handle.repoId, origin)
    }
    SymbolResolver.build(handleFor, env)
  }

  private def toRange(range: horizon.scip.index.ScipRange): Range =
    Range(range.startLine, range.startCharacter, range.endLine, range.endCharacter)

  /** Resolves the symbol at `(line, character)` and hands it to `use`: the occurrence
    * covering the position — the narrowest by span, when more than one does, which happens
    * for a definition's name sitting inside its own enclosing range — or, in a document
    * with no blob (a `release` snapshot ingested before ADR 0038), the definition covering it,
    * which Postgres holds precisely for every snapshot kind. That fallback is what lets an
    * editor that jumped into a release ask for the references of what it landed on
    * (ADR 0010). `None` when nothing sits at the position.
    */
  private def withSymbolAt[A](handle: DocumentHandle, env: Env, line: Int, character: Int)(
      use: Symbol => ZQuery[ViewerContext, Throwable, A]
  ): ZQuery[ViewerContext, Throwable, Option[A]] =
    blobQuery(handle, env).flatMap {
      case Some(contents) =>
        at(contents, line, character).map(occ =>
          symbolOf(handle, env, contents, occ.symbol)
        ) match {
          case None         => ZQuery.succeed(None)
          case Some(symbol) => use(symbol).map(Some(_))
        }
      case None =>
        ZQuery
          .fromZIO(
            Bridge.task(definitionAt(handle, env, line, character))(using env.resources.runner)
          )
          .flatMap {
            case None       => ZQuery.succeed(None)
            case Some(text) =>
              use(
                SymbolResolver
                  .build(SymbolHandle.parseGlobal(text, handle.repoId, originOf(handle)), env)
              )
                .map(Some(_))
          }
    }

  private def definitionAt(
      handle: DocumentHandle,
      env: Env,
      line: Int,
      character: Int
  ): IO[Option[String]] =
    definitionsOn(handle, env, line, line)
      .map(
        _.filter((_, range) => contains(range, line, character))
          .minByOption((_, range) => span(range))
          .map(_._1)
      )

  private object DefinitionsAt {
    import skunk.codec.all.*
    import skunk.implicits.*

    /** `(document, last line, first line)`: definitions overlapping the line range. */
    val onLine: skunk.Query[(DocumentId, Int, Int), (String, horizon.scip.index.ScipRange)] =
      sql"""SELECT s.symbol_text, d.sl, d.sc, d.el, d.ec
              FROM definition d JOIN symbol s ON s.id = d.symbol_id
             WHERE d.document_id = ${horizon.db.Codecs.documentId} AND d.sl <= $int4 AND d.el >= $int4"""
        .query(text *: int4 *: int4 *: int4 *: int4)
        .map { case (symbol, sl, sc, el, ec) =>
          (symbol, horizon.scip.index.ScipRange(sl, sc, el, ec))
        }
  }

  private def at(
      contents: OccurrenceBlobContents,
      line: Int,
      character: Int
  ): Option[ScipOccurrence] =
    contents
      .inLines(line, line)
      .filter(o => contains(o.range, line, character))
      .minByOption(o => span(o.range))

  private def contains(range: horizon.scip.index.ScipRange, line: Int, character: Int): Boolean = {
    val afterStart =
      line > range.startLine || (line == range.startLine && character >= range.startCharacter)
    // SCIP ranges are 0-based and end-exclusive (notes §6, spec §6), so a cursor sitting
    // on `endCharacter` belongs to whatever follows this token, not to this token.
    val beforeEnd =
      line < range.endLine || (line == range.endLine && character < range.endCharacter)
    afterStart && beforeEnd
  }

  private def span(range: horizon.scip.index.ScipRange): Long =
    (range.endLine.toLong - range.startLine.toLong) * 100000L + (range.endCharacter - range.startCharacter)

  private def hoverOf(symbol: Symbol): ZQuery[ViewerContext, Throwable, Hover] =
    (symbol.displayName <&> symbol.signature <&> symbol.documentation).map {
      case (displayName, signature, documentation) => Hover(displayName, signature, documentation)
    }
}
