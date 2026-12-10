package horizon.ingest

import cats.effect.std.UUIDGen
import cats.effect.{IO, Outcome, Resource}
import cats.syntax.all.*
import fs2.Stream
import skunk.Session

import horizon.db.{SnapshotId, SnapshotKind, SymbolId}
import horizon.objects.{ObjectKeys, ObjectStore, ObjectStoreException, ObjectUri}
import horizon.occurrence.{OccurrenceBlob, OccurrenceBlobContents, PreparedSource, SourceText}
import horizon.scip.index.{ExternalSymbols, ScipDocument, ScipOccurrence, SymbolInformation}
import horizon.scip.{PackageCoordinates, RepoId, ScipSymbol, SymbolKeys}

/** Ingest: one aggregated index becomes one snapshot (spec §4).
  *
  * The shape of the pipeline is forced by two sentences of the spec. "Peak memory scales
  * with the largest document" means documents arrive as a stream and are written one at a
  * time, never accumulated. "Ingest can write freely and then flip the status in a single
  * transaction" means each document commits on its own and the snapshot is invisible until
  * the end — which is safe only because every read filters `status = 'ready'`, and is what
  * avoids both a staging schema and a transaction held open for the length of a large
  * index.
  *
  * Object storage arrives as an interface ([[ObjectStore]]) so the write path is testable
  * against a real database without a bucket. File contents come from the index itself
  * (ADR 0014), which `horizon upload` fills in from the CI checkout.
  */
final class SnapshotIngest private (
    sessions: Resource[IO, Session[IO]],
    objects: ObjectStore[IO]
) {

  /** `external` is read once `documents` has been drained: it is what the reader kept of
    * the index's `external_symbols`, which may come anywhere among the documents
    * (`ScipIndexSource.externalSymbols`).
    */
  def run(
      request: SnapshotRequest,
      documents: Stream[IO, ScipDocument],
      external: IO[ExternalSymbols] = IO.pure(ExternalSymbols.empty),
      onProgress: Int => IO[Unit] = _ => IO.unit,
      progressEvery: Int = 10
  ): IO[IngestSummary] =
    sessions.use { session =>
      val writer = SnapshotWriter.sql(session, objects)
      for {
        repo      <- writer.resolveRepo(request.repo)
        placement <- writer.replaceSnapshot(repo, request)
        summary   <- placement match {
                     // Not this upload's to replace (ADR 0026): the index is not read.
                     case SnapshotPlacement.Kept(existing) => IO.pure(IngestSummary.kept(existing))
                     // A release's contents are a tag's upload's alone (ADR 0050).
                     case SnapshotPlacement.TookHead(existing) =>
                       IO.pure(IngestSummary.tookHead(existing))
                     // Another job's snapshot, still being written: nothing of it is
                     // touched, and this upload's job asks again later.
                     case SnapshotPlacement.Waits(existing) =>
                       IO.raiseError(ReleaseBeingWritten(existing))
                     case SnapshotPlacement.Created(snapshot, kind) =>
                       ingest(
                         writer,
                         request,
                         kind,
                         repo,
                         snapshot,
                         documents,
                         external,
                         onProgress,
                         progressEvery
                       )
                         .guaranteeCase {
                           case Outcome.Errored(failure) =>
                             // Best-effort: if the session itself broke, do not let
                             // markFailed's secondary failure mask the original ingest error.
                             writer.markFailed(snapshot, describe(failure)).handleError(_ => ())
                           case Outcome.Canceled() =>
                             writer.markFailed(snapshot, "ingest cancelled").handleError(_ => ())
                           case Outcome.Succeeded(_) => IO.unit
                         }
                   }
      } yield summary
    }

  private def ingest(
      writer: SnapshotWriter,
      request: SnapshotRequest,
      kind: SnapshotKind,
      repo: RepoId,
      snapshot: SnapshotId,
      documents: Stream[IO, ScipDocument],
      external: IO[ExternalSymbols],
      onProgress: Int => IO[Unit],
      progressEvery: Int
  ): IO[IngestSummary] = {
    val step = math.max(1, progressEvery)
    for {
      documented <- documents.zipWithIndex
                      .evalMap { case (document, idx) =>
                        val count = (idx + 1L).toInt
                        writeDocument(writer, request, kind, repo, snapshot, document)
                          .flatTap(_ => IO.whenA(count % step == 0)(onProgress(count)))
                      }
                      .compile
                      .foldMonoid
      externals <- external.flatMap(writeExternal(writer, repo, snapshot, _))
      tally      = documented |+| externals
      _         <- linkPackages(writer, snapshot, tally)
      _         <- recordAliases(writer, request, repo, snapshot, tally)
      _         <- request.dependencies.traverse_(writer.recordDependencies(snapshot, _))
      _         <- writer.markReady(snapshot, tally.sentinelRatio)
    } yield IngestSummary(
      snapshotId = snapshot,
      kept = false,
      note = None,
      documents = tally.documents,
      symbols = tally.symbols,
      definitions = tally.definitions,
      postings = tally.postings,
      relationships = tally.relationships,
      blobs = tally.blobs,
      sources = tally.sources,
      warnings = tally.warnings,
      sentinelRatio = tally.sentinelRatio
    )
  }

  /** One document, in one transaction.
    *
    * Order matters in one place: the occurrence blob and the source text are written to
    * object storage *before* the `document` row that names them. An object nobody
    * references is garbage the retention pass can collect; a row pointing at an object
    * that does not exist is a file that fails to open.
    */
  private def writeDocument(
      writer: SnapshotWriter,
      request: SnapshotRequest,
      kind: SnapshotKind,
      repo: RepoId,
      snapshot: SnapshotId,
      rawDocument: ScipDocument
  ): IO[Tally] = {
    // The indexer's own `relative_path` is nominally already repo-relative, but nothing
    // stops `./`, doubled slashes, or a stray `..` from reaching us — and an unnormalized
    // path here would both miss `git.blob` (which looks the path up verbatim) and let the
    // same file show up as two different `document` rows across runs.
    val document =
      rawDocument.copy(relativePath = ScipDocument.normalizePath(rawDocument.relativePath))
    val parsed = ParsedDocument.of(document, repo)

    val preparedSource = document.text.map(text => text -> SourceText.prepare(text))
    val sourceToStore  = preparedSource.collect { case (text, Right(prepared)) => (text, prepared) }
    val sourceWarning  = preparedSource match {
      case None =>
        Some(
          (
            "missing_source_text",
            s"${document.relativePath} has no source text: the index carried none"
          )
        )
      case Some((_, Left(tooLarge))) =>
        Some(("source_text_too_large", s"${document.relativePath}: ${tooLarge.message}"))
      case Some((_, Right(_))) => None
    }
    // Ranges the reader left out because they describe no text and are not scalac's
    // right-associative select (notes §6, ADR 0031): one warning per document, so a file
    // full of them is one line rather than hundreds; `rejected_range` keeps every one.
    val rangeWarning = Option.when(document.rejected.nonEmpty) {
      val shown = document.rejected.take(SnapshotIngest.RejectedRangesShown).map(_.describe)
      val more  = document.rejected.size - shown.size
      (
        "malformed_range",
        s"${document.relativePath}: ${document.rejected.size} range(s) describe no text " +
          s"(negative, or ending before they start): ${shown.mkString("; ")}" +
          (if more > 0 then s"; and $more more" else "")
      )
    }
    val warnings = sourceWarning.toList ++ rangeWarning.toList
    val facts    = sourceToStore.map(_._2.facts)

    for {
      (blobUri, source) <- (
                             storeBlob(snapshot, document),
                             sourceToStore.traverse { case (rawText, prepared) =>
                               storeSource(writer, kind, repo, prepared, rawText)
                             }
                           ).parTupled
      tally <- writer.transact {
                 for {
                   documentId <- writer.insertDocument(
                                   snapshot,
                                   document.relativePath,
                                   document.language,
                                   facts,
                                   blobUri,
                                   source,
                                   request.tracked(document.relativePath)
                                 )
                   ids          <- writer.internSymbols(parsed.symbolRows)
                   definitions   = parsed.definitionRows(snapshot, documentId, ids)
                   postings      = parsed.postingRows(snapshot, documentId, repo, ids)
                   relationships = parsed.relationshipRows(snapshot, ids)
                   _            <- writer.insertDefinitions(definitions)
                   _            <- writer.insertPostings(postings)
                   _            <- writer.insertRelationships(relationships)
                   _            <- writer.insertRejectedRanges(snapshot, documentId, document.rejected)
                   // A file with no (or oversized) contents is a warning, not a failure
                   // (ADR 0014): everything except the file's text still works. So is an
                   // impossible range (ADR 0031): everything except that position works.
                   _ <- warnings.traverse_ { case (kind, detail) =>
                          writer.warn(snapshot, kind, detail)
                        }
                 } yield Tally(
                   documents = 1,
                   symbols = ids.size,
                   definitions = definitions.size,
                   postings = postings.size,
                   relationships = relationships.size,
                   blobs = if blobUri.isDefined then 1 else 0,
                   sources = if source.isDefined then 1 else 0,
                   warnings = warnings.size,
                   ownDefinitions = parsed.ownDefinitions,
                   sentinelDefinitions = parsed.sentinelDefinitions,
                   provided = parsed.provided,
                   consumed = parsed.consumed,
                   aliases = parsed.inferredAliases
                 )
               }
    } yield tally
  }

  /** The relationships of the index's external symbols (ADR 0045), in one transaction
    * after every document's. A symbol either end names is interned like any other, with
    * no metadata: what an external symbol says about itself is not read
    * ([[horizon.scip.index.ExternalSymbol]]), so a symbol another repository defines keeps
    * its name and kind from that repository's index, or from its own string.
    */
  private def writeExternal(
      writer: SnapshotWriter,
      repo: RepoId,
      snapshot: SnapshotId,
      external: ExternalSymbols
  ): IO[Tally] = {
    val parsed  = ParsedDocument.ofExternal(external, repo)
    val warning = Option.when(external.dropped > 0)(
      (
        "external_symbols_dropped",
        s"${external.dropped} of ${external.seen} external symbols were not read: their " +
          s"relationships would have gone past ${ExternalSymbols.MaxRelationships}"
      )
    )
    if parsed.globals.isEmpty && warning.isEmpty then IO.pure(Tally())
    else
      writer.transact {
        for {
          ids          <- writer.internSymbols(parsed.symbolRows)
          relationships = parsed.relationshipRows(snapshot, ids)
          _            <- writer.insertRelationships(relationships)
          _            <- warning.traverse_ { case (kind, detail) => writer.warn(snapshot, kind, detail) }
        } yield Tally(
          symbols = ids.size,
          relationships = relationships.size,
          warnings = warning.toList.size
        )
      }
  }

  /** Both snapshot kinds keep their text: a `release` is where an exact cross-repo jump
    * lands (spec §2), and the file has to show.
    *
    * Once per repository and content (ADR 0033): a text this repository already has stored
    * is claimed and not written again, which is most of them, since consecutive snapshots
    * share almost every file. The object is written after its row is claimed and before
    * any document names it, so a row may lack its object, which `stored` says, but a
    * document never does.
    */
  private def storeSource(
      writer: SnapshotWriter,
      kind: SnapshotKind,
      repo: RepoId,
      prepared: PreparedSource,
      rawText: String
  ): IO[SourceTextClaim] = {
    val sha = prepared.facts.gitBlobSha
    for {
      generation <- UUIDGen.randomUUID[IO]
      candidate   = ObjectKeys.sourceText(repo.value, sha, generation)
      claim      <- writer.claimSourceText(repo, sha, objects.uriOf(candidate).render)
      _          <- IO.unlessA(claim.stored) {
             for {
               // Upload to the claimed row's own URI, not `candidate`: a racing
               // worker that created the row won with its generation UUID, and
               // every writer for that row must write to that key.
               key <- IO.fromEither(
                        ObjectUri.parse(claim.uri).bimap(ObjectStoreException(_), _.key)
                      )
               _ <- objects.put(key, prepared.compressed)
               _ <- writer.markSourceTextStored(claim.id)
             } yield ()
           }
      // Cross-repo text search searches default-branch `branch_head` snapshots only (ADR
      // 0027, 0039): skip `release` snapshots so old versions do not bloat the GIN index
      // (`kind` is the row's, so a tag's upload that kept a branch's head is indexed),
      // and skip unchanged content whose `source_text` row is already indexed. Texts over
      // `MaxSearchTextBytes` or containing NUL bytes (which Postgres `text` rejects) are
      // left out of the search index without failing ingest.
      _ <- IO.whenA(
             kind == SnapshotKind.BranchHead &&
               !claim.searchIndexed &&
               prepared.byteLength <= SnapshotIngest.MaxSearchTextBytes &&
               rawText.nonEmpty &&
               !rawText.contains('\u0000')
           )(writer.indexSourceText(claim.id, rawText))
    } yield claim
  }

  /** Every snapshot gets its blobs, a release too (ADR 0038): a definition in a library is
    * where navigation arrives, and going on from there needs what that file refers to.
    *
    * A document without occurrences gets none, which is every file `horizon upload` added
    * because the index did not name it (ADR 0033): a document without a blob answers with
    * its definitions, and it has none, so the blob would only say the same thing again.
    */
  private def storeBlob(snapshot: SnapshotId, document: ScipDocument): IO[Option[String]] =
    if document.occurrences.isEmpty then IO.pure(None)
    else
      objects
        .put(
          ObjectKeys.occurrenceBlob(snapshot.value, document.relativePath),
          OccurrenceBlob.encode(OccurrenceBlobContents.of(document))
        )
        .map(uri => Some(uri.render))

  /** Package attribution (spec §4): provided from the coordinates of symbols this snapshot
    * *defines*, consumed from the ones it only *references*.
    *
    * Sentinel coordinates are excluded — `. .` is not a package (notes §8), and the schema
    * rejects it outright so that the onboarding queue of §7 stays actionable. A symbol
    * both defined and referenced here counts as provided only: "consumes" should mean a
    * dependency, not a repository's own code.
    *
    * Every snapshot records both, a release too (ADR 0050 decision 5), so that a snapshot
    * can gain or lose a head without being ingested again. What keeps a release's
    * dependencies from being pinned by it, and every library an indexed library uses from
    * waiting to be indexed too, is on the reading side: `droppable_release_snapshot` and
    * `unprovided_package` count the consumers that are heads.
    */
  private def linkPackages(
      writer: SnapshotWriter,
      snapshot: SnapshotId,
      tally: Tally
  ): IO[Unit] = {
    val provided = tally.provided.toVector
    val consumed = (tally.consumed -- tally.provided).toVector
    for {
      ids <- writer.upsertPackages(provided ++ consumed)
      _   <- writer.linkPackages(
             snapshot,
             provided.flatMap(ids.get),
             consumed.flatMap(ids.get)
           )
    } yield ()
  }

  /** The snapshot's package aliases (ADR 0051): what the upload stated, and what its
    * documents showed. A copy is an alias of the snapshot like any other; its versions
    * are kept for the repository, when this upload is one that may state them.
    */
  private def recordAliases(
      writer: SnapshotWriter,
      request: SnapshotRequest,
      repo: RepoId,
      snapshot: SnapshotId,
      tally: Tally
  ): IO[Unit] = {
    val stated = request.aliases.filter(_.wellFormed)
    writer.recordAliases(snapshot, stated.map(_.pair), tally.aliases) *>
      IO.whenA(request.statesCopies)(writer.recordCopies(repo, stated.filter(_.versions.isDefined)))
  }

  private def describe(failure: Throwable): String =
    Option(failure.getMessage).getOrElse(failure.getClass.getName)
}

object SnapshotIngest {

  /** `instance`, per the house naming for a trait-shaped thing you construct once at
    * startup. The constructor is private so there is one way to build it.
    */
  def instance(sessions: Resource[IO, Session[IO]], objects: ObjectStore[IO]): SnapshotIngest =
    new SnapshotIngest(sessions, objects)

  /** How many of a document's rejected ranges its `malformed_range` warning spells out;
    * the rest are counted. Enough to find the construct, short enough to read.
    */
  val RejectedRangesShown: Int = 5

  /** Largest source text (UTF-8 bytes) indexed into `source_text_search` (ADR 0039):
    * matches `TrackedFiles.MaxFileBytes` (1 MiB) so every tracked text file uploaded via
    * ADR 0033 is searchable while multi-megabyte generated sources do not bloat the GIN
    * index.
    */
  val MaxSearchTextBytes: Int = 1024 * 1024
}

/** Running totals, combined with [[cats.Monoid]] as documents stream past.
  *
  * A monoid rather than a `var`: the stream is sequential today, but nothing in the design
  * says it has to stay that way, and a fold that is already associative is one less thing
  * to revisit when a document-level `parEvalMap` shows up.
  */
private final case class Tally(
    documents: Int = 0,
    symbols: Int = 0,
    definitions: Int = 0,
    postings: Int = 0,
    relationships: Int = 0,
    blobs: Int = 0,
    sources: Int = 0,
    warnings: Int = 0,
    ownDefinitions: Int = 0,
    sentinelDefinitions: Int = 0,
    provided: Set[(String, String)] = Set.empty,
    consumed: Set[(String, String)] = Set.empty,
    /** Package names the documents showed to be one package (ADR 0051), smaller first. */
    aliases: Set[(String, String)] = Set.empty
) {

  /** The share of this snapshot's own definitions that carry no coordinates (spec §7).
    *
    * A classification signal, not an alarm: 1.0 is a normal leaf repository, and most of
    * the estate looks like that.
    */
  def sentinelRatio: Double =
    if ownDefinitions == 0 then 0.0 else sentinelDefinitions.toDouble / ownDefinitions
}

private object Tally {
  given cats.Monoid[Tally] with {
    def empty: Tally = Tally()

    def combine(left: Tally, right: Tally): Tally =
      Tally(
        documents = left.documents + right.documents,
        // Symbol counts are per document and a symbol recurs across documents, so this is
        // "interning operations", not distinct symbols. Named `symbols` in the summary
        // because that is what it costs; the distinct count is a query away.
        symbols = left.symbols + right.symbols,
        definitions = left.definitions + right.definitions,
        postings = left.postings + right.postings,
        relationships = left.relationships + right.relationships,
        blobs = left.blobs + right.blobs,
        sources = left.sources + right.sources,
        warnings = left.warnings + right.warnings,
        ownDefinitions = left.ownDefinitions + right.ownDefinitions,
        sentinelDefinitions = left.sentinelDefinitions + right.sentinelDefinitions,
        provided = left.provided ++ right.provided,
        consumed = left.consumed ++ right.consumed,
        aliases = left.aliases ++ right.aliases
      )
  }
}

/** One document's symbols, parsed and keyed, before anything is written.
  *
  * Separated from the writing so the mapping is a pure function of the document and the
  * repository — which is what makes the sentinel-scoping rule (spec §2, §7 requirement 1)
  * checkable without a database.
  */
private final case class ParsedDocument(
    globals: Map[String, ScipSymbol.Global],
    occurrences: Vector[ScipOccurrence],
    information: Map[String, SymbolInformation],
    repo: RepoId
) {
  private def keys(symbol: ScipSymbol.Global) = SymbolKeys.of(symbol, repo)

  def symbolRows: Vector[SymbolRow] =
    globals.values.toVector.map { symbol =>
      val both = keys(symbol)
      val meta = information.get(symbol.text)
      SymbolRow(
        hash = both.hash,
        key = both.key,
        nameKey = SymbolKeys.nameKey(symbol),
        text = symbol.text,
        packageName = symbol.packageName,
        packageVersion = symbol.packageVersion,
        descriptors = symbol.descriptors,
        isSentinel = symbol.isSentinelPackage,
        displayName = meta.flatMap(_.displayName),
        // proto3's unset int is 0 ("UnspecifiedKind"), which COALESCE would otherwise
        // treat as real data and use to clobber a kind_num a previous snapshot provided.
        kindNum = meta.map(_.kindNum).filter(_ != 0),
        fallbackName = symbol.fallbackDisplayName
      )
    }

  /** Definitions come from the *occurrences* — `roles & 1` is the only role our indexer
    * writes (notes §5) — and their metadata from `SymbolInformation` when there is any. A
    * definition with no metadata is still a definition, and losing it would be losing
    * go-to-definition for that symbol.
    */
  def definitionRows(
      snapshot: SnapshotId,
      document: horizon.db.DocumentId,
      ids: Map[horizon.scip.Digest128, SymbolId]
  ): Vector[DefinitionRow] =
    for {
      occurrence <- occurrences.filter(_.isDefinition)
      symbol     <- globals.get(occurrence.symbol).toVector
      id         <- ids.get(keys(symbol).hash).toVector
    } yield {
      val meta = information.get(symbol.text)
      DefinitionRow(
        symbol = id,
        snapshot = snapshot,
        document = document,
        startLine = occurrence.range.startLine,
        startCharacter = occurrence.range.startCharacter,
        endLine = occurrence.range.endLine,
        endCharacter = occurrence.range.endCharacter,
        enclosing = occurrence.enclosingRange.map { range =>
          (range.startLine, range.startCharacter, range.endLine, range.endCharacter)
        },
        documentation = meta.map(_.documentation).getOrElse(Vector.empty),
        signature = meta.flatMap(_.signature)
      )
    }

  /** Tier 1 (spec §3): one row per `(symbol, document)`, carrying how many times the symbol
    * is *referenced* in that document and whether one of its occurrences is its definition.
    *
    * The defining occurrence is not a reference to the symbol, so it does not count
    * towards `ref_count` — the same rule the `symbol_document.ref_count` comment states,
    * with `has_definition` recording that the definition itself is here. A file that only
    * defines a symbol therefore posts a `ref_count` of 0, which is why `V4` relaxed that
    * column's check to `>= 0`.
    */
  def postingRows(
      snapshot: SnapshotId,
      document: horizon.db.DocumentId,
      repo: RepoId,
      ids: Map[horizon.scip.Digest128, SymbolId]
  ): Vector[PostingRow] =
    occurrences
      .groupBy(_.symbol)
      .toVector
      .flatMap { (text, group) =>
        for {
          symbol <- globals.get(text).toVector
          id     <- ids.get(keys(symbol).hash).toVector
        } yield PostingRow(
          symbol = id,
          symbolKey = keys(symbol).key,
          document = document,
          snapshot = snapshot,
          repo = repo,
          refCount = group.count(occurrence => !occurrence.isDefinition),
          hasDefinition = group.exists(_.isDefinition)
        )
      }

  /** Relationship targets are symbols too, often global ones from another package
    * (`java/lang/Object#toString().`), so they are interned alongside everything else.
    */
  def relationshipRows(
      snapshot: SnapshotId,
      ids: Map[horizon.scip.Digest128, SymbolId]
  ): Vector[RelationshipRow] = {
    val rows =
      for {
        (text, info) <- information.toVector
        from         <- globals.get(text).toVector
        fromId       <- ids.get(keys(from).hash).toVector
        relationship <- info.relationships
        to           <- globals.get(relationship.symbol).toVector
        toId         <- ids.get(keys(to).hash).toVector
      } yield RelationshipRow(
        snapshot = snapshot,
        from = fromId,
        to = toId,
        flags = ParsedDocument.flags(relationship)
      )
    // One `(from, to)` pair can arrive more than once from a single document's own
    // `SymbolInformation.relationships` (e.g. a target noted as both a reference and an
    // implementation). The batch insert below hits each conflict target once per
    // statement, so Postgres rejects a second row for the same pair in one `VALUES`
    // list (SQLSTATE 21000) — merge those here instead, the same way the schema merges
    // them across documents, by OR-ing the flags.
    rows
      .groupMapReduce(row => (row.from, row.to))(identity)((left, right) =>
        left.copy(flags = left.flags | right.flags)
      )
      .values
      .toVector
  }

  private def definedHere: Vector[ScipSymbol.Global] =
    occurrences.filter(_.isDefinition).flatMap(occurrence => globals.get(occurrence.symbol))

  def ownDefinitions: Int = definedHere.size

  def sentinelDefinitions: Int = definedHere.count(_.isSentinelPackage)

  def provided: Set[(String, String)] =
    definedHere.flatMap(ParsedDocument.coordinates).toSet

  def consumed: Set[(String, String)] =
    globals.values.toVector.flatMap(ParsedDocument.coordinates).toSet -- provided

  /** The package names this document shows to be one package (ADR 0051 decision 2): two
    * definition occurrences with the same range, whose symbols have the same scheme and
    * descriptors and different package names. That is what a library indexed in two of
    * its builds looks like, since the sources they share are one document (ADR 0049) and
    * each definition in it has a symbol for each build.
    *
    * The same descriptors are asked for because one range often defines several things (a
    * case class and its companion, a field and its accessor), which differ in their
    * descriptors and share a package. Neither `local` symbols nor the sentinel package
    * infer one, and the versions are not compared.
    */
  def inferredAliases: Set[(String, String)] =
    occurrences
      .filter(_.isDefinition)
      .flatMap(occurrence => globals.get(occurrence.symbol).map(occurrence.range -> _))
      .filterNot(_._2.isSentinelPackage)
      .groupMap((range, symbol) => (range, symbol.scheme, symbol.descriptors))(_._2.packageName)
      .values
      .flatMap(_.distinct.combinations(2).map(pair => PackageAlias.ordered(pair(0), pair(1))))
      .toSet
}

private object ParsedDocument {

  /** Parses every symbol string the document mentions, keeping the ones that are global.
    *
    * Locals are dropped here rather than filtered later: `local N` is document-scoped
    * (notes §7), it means different things in different files, and the whole reason it must
    * never reach the `symbol` table is that nothing downstream could tell. Its metadata is
    * already in the occurrence blob.
    *
    * A symbol string we cannot parse costs that one symbol and nothing else, which is the
    * same stance `horizon.scip` takes: an ingest that aborted a snapshot over one bad
    * string would lose a whole repository's navigation to a single malformed symbol.
    */
  def of(document: ScipDocument, repo: RepoId): ParsedDocument = {
    val mentioned =
      document.occurrences.map(_.symbol) ++
        document.symbols.map(_.symbol) ++
        document.symbols.flatMap(_.relationships.map(_.symbol))

    val globals = mentioned.distinct.flatMap { text =>
      ScipSymbol.parse(text) match {
        case Right(symbol: ScipSymbol.Global) => Some(text -> symbol)
        case _                                => None
      }
    }

    ParsedDocument(
      globals = globals.toMap,
      occurrences = document.occurrences,
      information = document.symbols.map(info => info.symbol -> info).toMap,
      repo = repo
    )
  }

  /** The external symbols' relationships, as a document with no occurrences whose
    * `SymbolInformation` carries nothing but them: no name, no kind, no text. Every row it
    * gives is a symbol or a relationship; it defines, posts and provides nothing.
    */
  def ofExternal(external: ExternalSymbols, repo: RepoId): ParsedDocument = {
    // An entry per symbol, whichever way the index spelled it: two entries naming one
    // symbol give it the relationships of both.
    val information = external.kept
      .groupMapReduce(_.symbol)(_.relationships)(_ ++ _)
      .map { (symbol, relationships) =>
        symbol -> SymbolInformation(
          symbol = symbol,
          kindNum = 0,
          displayName = None,
          documentation = Vector.empty,
          signature = None,
          enclosingSymbol = None,
          relationships = relationships
        )
      }
    val mentioned = external.kept.flatMap(e => e.symbol +: e.relationships.map(_.symbol))
    val globals   = mentioned.distinct.flatMap { text =>
      ScipSymbol.parse(text) match {
        case Right(symbol: ScipSymbol.Global) => Some(text -> symbol)
        case _                                => None
      }
    }
    ParsedDocument(
      globals = globals.toMap,
      occurrences = Vector.empty,
      information = information,
      repo = repo
    )
  }

  /** The bit order of `symbol_relationship.flags`, matching the migration's comment and the
    * occurrence blob's packing.
    */
  def flags(relationship: horizon.scip.index.Relationship): Int =
    (if relationship.isReference then 1 else 0) |
      (if relationship.isImplementation then 2 else 0) |
      (if relationship.isTypeDefinition then 4 else 0) |
      (if relationship.isDefinition then 8 else 0)

  /** `(name, version)` for a real package, or nothing for the sentinel, nor for a package
    * of unknown version (`example.com/m .`, which scip-go writes for a module it cannot
    * version): `package` refuses a `.` version, and a release could never provide it.
    */
  def coordinates(symbol: ScipSymbol.Global): Option[(String, String)] =
    symbol.coordinates match {
      case PackageCoordinates.Unknown    => None
      case _ if symbol.hasUnknownVersion => None
      case other                         => Some((other.packageName, other.packageVersion))
    }
}
