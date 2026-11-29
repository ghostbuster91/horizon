package horizon.api

import cats.effect.IO
import zio.query.ZQuery

import horizon.db.{DocumentId, SnapshotId}
import horizon.git.MirrorRepo
import horizon.objects.ObjectUri
import horizon.occurrence.{OccurrenceBlob, OccurrenceBlobContents}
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
    cloneUrl: String,
    commitSha: String,
    ref: String,
    relativePath: String,
    language: Option[String],
    occurrenceBlobUri: Option[String]
)

final case class Document(
    path: String,
    language: Option[String],
    text: ZQuery[ViewerContext, Throwable, String],
    occurrences: OccurrencesArgs => ZQuery[ViewerContext, Throwable, List[Occurrence]],
    hover: PositionArgs => ZQuery[ViewerContext, Throwable, Option[Hover]],
    definition: PositionArgs => ZQuery[ViewerContext, Throwable, List[Location]],
    references: DocumentReferencesArgs => ZQuery[ViewerContext, Throwable, ReferenceConnection]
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
      text = ZQuery.fromZIO(Bridge.task(loadText(handle, env))(using env.resources.ioRuntime)),
      occurrences = args => occurrencesQuery(handle, args, env),
      hover = args =>
        withOccurrenceAt(handle, env, args.line, args.character)((_, symbol) => hoverOf(symbol)),
      definition = args =>
        withOccurrenceAt(handle, env, args.line, args.character)((_, symbol) =>
          symbol.definition.map(_.toList)
        )
          .map(_.getOrElse(Nil)),
      references = args =>
        withOccurrenceAt(handle, env, args.line, args.character)((_, symbol) =>
          symbol.references(SymbolReferencesArgs(args.first, args.after, args.scope))
        ).map(_.getOrElse(ReferencesResolver.empty))
    )

  private def loadText(handle: DocumentHandle, env: Env): IO[String] =
    env.resources.git
      .open(MirrorRepo(handle.repoOrg, handle.repoName, handle.cloneUrl), handle.commitSha)
      .use(_.contents(handle.relativePath))
      .map(_.fold("")(_.decodeUtf8Lenient))

  private def loadBlob(handle: DocumentHandle, env: Env): IO[Option[OccurrenceBlobContents]] =
    handle.occurrenceBlobUri match {
      case None      => IO.pure(None)
      case Some(uri) =>
        for {
          parsed <-
            IO.fromEither(ObjectUri.parse(uri).left.map(e => IllegalStateException(e.message)))
          bytes   <- env.resources.objects.get(parsed)
          decoded <- IO.fromEither(
                       OccurrenceBlob.decode(bytes).left.map(e => IllegalStateException(e.toString))
                     )
        } yield Some(decoded)
    }

  private def blobQuery(
      handle: DocumentHandle,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[OccurrenceBlobContents]] =
    ZQuery.fromZIO(Bridge.task(loadBlob(handle, env))(using env.resources.ioRuntime))

  private def occurrencesQuery(
      handle: DocumentHandle,
      args: OccurrencesArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[Occurrence]] =
    blobQuery(handle, env).map {
      case None           => Nil
      case Some(contents) =>
        val startLine = args.startLine.getOrElse(0)
        val endLine   = args.endLine.getOrElse(Int.MaxValue)
        contents
          .inLines(startLine, endLine)
          .toList
          .map(occ => toOccurrence(handle, env, contents, occ))
    }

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
    val origin = Some(
      SymbolOrigin(handle.snapshotId, handle.repoId, handle.repoOrg, Some(handle.documentId))
    )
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

  /** Resolves the occurrence covering `(line, character)` — the narrowest match by span,
    * when more than one does, which happens for a definition's name sitting inside its own
    * enclosing range — and hands its decoded `Symbol` to `use`. `None` either when the
    * document has no blob (a `release` snapshot, spec §3's known cliff) or nothing sits at
    * that position.
    */
  private def withOccurrenceAt[A](handle: DocumentHandle, env: Env, line: Int, character: Int)(
      use: (ScipOccurrence, Symbol) => ZQuery[ViewerContext, Throwable, A]
  ): ZQuery[ViewerContext, Throwable, Option[A]] =
    blobQuery(handle, env).flatMap { maybeContents =>
      val found = maybeContents.flatMap(contents =>
        at(contents, line, character).map(occ => (occ, symbolOf(handle, env, contents, occ.symbol)))
      )
      found match {
        case None                => ZQuery.succeed(None)
        case Some((occ, symbol)) => use(occ, symbol).map(Some(_))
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
