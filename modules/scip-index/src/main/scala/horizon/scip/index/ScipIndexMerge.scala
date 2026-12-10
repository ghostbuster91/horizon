package horizon.scip.index

import java.io.{InputStream, OutputStream}

import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*

import cats.data.NonEmptyList
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import com.google.protobuf.{
  CodedInputStream,
  CodedOutputStream,
  InvalidProtocolBufferException,
  WireFormat
}
import org.scip_code.scip as wire

import horizon.scip.{PackageCoordinates, ScipSymbol}

/** Writes the indexes of one job as one index (ADR 0049), filling in `Document.text` on the
  * way as [[ScipTextFill]] describes.
  *
  * A repository with several indexers, or with several builds of one library, gets one
  * snapshot of a commit. So `horizon upload` sends one index:
  *
  *   - **One metadata**, the first index's, with the source root as its `project_root`. The
  *     others' are read, for where their index is rooted and which tool wrote it, and not
  *     written: a second one is what [[ScipIndexError.MultipleMetadata]] refuses.
  *   - **Every index's documents.** A path is written from the source root: an index
  *     rooted below it ([[IndexPlacement.prefix]]) has that directory put in front of each
  *     `relative_path`.
  *   - **A path two indexes name is one document** ([[MergedDocument]]), with the
  *     occurrences and symbols of both. That is a library's shared sources, indexed once
  *     for each of its builds.
  *   - **Every other top-level field of every index**, `external_symbols` above all, copied
  *     without being interpreted.
  *   - The tracked files no index names, once, and which indexed files git does not track,
  *     asked of the whole checkout.
  *   - With `allPackagesLocal`, every package the indexes define written as a local
  *     package ([[LocalPackages]], ADR 0053).
  *
  * What is kept of [[ScipTextFill]]'s promise: a document that needs neither a text, a new
  * path nor a merge is written back as the exact bytes it arrived as, and so is the first
  * index's metadata when its `project_root` already is the source root.
  *
  * **Memory.** With one index, the largest document, as in [[ScipIndexReader]]. With
  * several, or with `allPackagesLocal`, the indexes are read twice. The first pass keeps
  * every document's path, to learn which ones more than one index names, and the
  * packages the documents define. The second holds each of those documents,
  * as the bytes it arrived as, from the first index that names it until the last one has,
  * and writes every other document as it comes. Two builds of one library share most of
  * their sources, so that is most of the first index, held while the second is read.
  */
object ScipIndexMerge {

  /** One of the indexes to merge.
    *
    * `open` is used twice when there are several indexes, or when their packages are made
    * local, so it has to open the index anew each time. `place` says where the index is rooted, from its own metadata, and
    * may fail: an index that cannot be placed fails the merge.
    */
  final case class Input(
      /** What to call the index in a refusal: its file's path. */
      name: String,
      open: Resource[IO, InputStream],
      place: ScipMetadata => IO[IndexPlacement]
  )

  /** What a merge wrote: the fill's totals, and the tool of each index, in the order the
    * indexes were given, each once. `localPackages` is every package written as a local
    * one, as the `(name, version)` the indexes gave it, sorted: empty unless the merge was
    * asked to.
    */
  final case class Result(
      summary: FillSummary,
      tools: Vector[ToolInfo],
      localPackages: Vector[(String, String)] = Vector.empty
  )

  /** Merges `indexes` into `out`.
    *
    * `projectRoot` is the source root, as the merged metadata names it. `checkout` is asked
    * once, after the last index, for the files no index names and for the indexed files
    * git does not track, with every path the merged index names from the source root; its
    * `read` is not used, each index having its own ([[IndexPlacement.texts]]).
    *
    * `allPackagesLocal` says the repository publishes nothing (ADR 0053): every package a
    * document of these indexes defines a symbol of is written as a local package,
    * wherever one of its symbols is named.
    *
    * `out` is not closed; the caller owns it. It is flushed before returning.
    */
  def merge(
      indexes: NonEmptyList[Input],
      out: OutputStream,
      projectRoot: String,
      checkout: SourceTexts[IO],
      allPackagesLocal: Boolean = false
  ): IO[Result] =
    run(
      indexes,
      out,
      ScipIndexReader.MaxFrameBytes,
      Some(projectRoot),
      _ => checkout,
      allPackagesLocal
    )

  /** `projectRoot` is `None` for [[ScipTextFill.fill]], which leaves the metadata as it
    * is; `checkout` is chosen from the placements, since there it is the one index's own
    * sources.
    */
  private[index] def run(
      indexes: NonEmptyList[Input],
      out: OutputStream,
      maxFrameBytes: Int,
      projectRoot: Option[String],
      checkout: NonEmptyList[IndexPlacement] => SourceTexts[IO],
      allPackagesLocal: Boolean = false
  ): IO[Result] =
    for {
      sink <- IO.blocking(CodedOutputStream.newInstance(out))
      scan <-
        if indexes.tail.isEmpty && !allPackagesLocal then IO.pure(Scan.none)
        else scanned(indexes, maxFrameBytes, allPackagesLocal)
      pass  = Pass(sink, maxFrameBytes, projectRoot, scan, several = indexes.tail.nonEmpty)
      read <- indexes.zipWithIndex.foldLeftM(Copied.start) { case (state, (input, ordinal)) =>
                named(input, pass.several)(copy(pass, input, ordinal, state))
              }
      // Only if an index changed between the two passes: what is held is still written.
      done <- read.held.toVector.sortBy(_._1).foldLeftM(read.copy(held = Map.empty)) {
                case (state, (path, parts)) => writeMerged(pass, path, parts, state)
              }
      placements <- NonEmptyList
                      .fromFoldable(done.opened.map(_.placement))
                      .liftTo[IO](ScipIndexException(ScipIndexError.EmptyIndex))
      texts      = checkout(placements)
      appended  <- appendUnindexed(texts, done.indexed, done.summary, sink)
      _         <- IO.blocking(sink.flush())
      untracked <- texts.untracked(done.indexed)
    } yield Result(
      appended.copy(untracked = untracked.map(_.toVector.sorted)),
      done.opened.map(_.tool).distinct,
      scan.local.toVector.sorted
    )

  /** What both passes share. */
  private final case class Pass(
      sink: CodedOutputStream,
      maxFrameBytes: Int,
      projectRoot: Option[String],
      scan: Scan,
      several: Boolean
  )

  /** What the first pass learnt: where each index is rooted, for each path more than one
    * document names, how many do, and the packages to write as local ones (ADR 0053).
    * Empty for a single index whose packages stay as they are, which is read once.
    */
  private final case class Scan(
      placements: Vector[IndexPlacement],
      shared: Map[String, Int],
      local: Set[(String, String)]
  )

  private object Scan {
    val none: Scan = Scan(Vector.empty, Map.empty, Set.empty)
  }

  /** What the first pass has read so far. */
  private final case class Scanned(
      placements: Vector[IndexPlacement],
      counts: Map[String, Int],
      defined: Set[(String, String)]
  )

  /** An index whose metadata has been read. */
  private[index] final case class Opened(name: String, tool: ToolInfo, placement: IndexPlacement)

  /** A document held for the others that name its path, as the bytes it arrived as. */
  private final case class Held(index: Int, bytes: Array[Byte])

  private final case class Copied(
      summary: FillSummary,
      /** Every path written so far, as written. */
      indexed: Set[String],
      held: Map[String, Vector[Held]],
      /** By the index's position among the inputs. */
      opened: Vector[Opened]
  ) {
    def wrote(path: String, outcome: FillOutcome): Copied =
      copy(summary = summary.add(path, outcome), indexed = indexed + path)
  }

  private object Copied {
    val start: Copied = Copied(FillSummary.empty, Set.empty, Map.empty, Vector.empty)
  }

  /** A document's path in the merged index: from the source root, and left as the indexer
    * wrote it when the index is rooted there.
    */
  private def rebased(prefix: String, path: String): String =
    if prefix.isEmpty then path else ScipDocument.normalizePath(s"$prefix/$path")

  /** The first pass: every index's placement, the paths named more than once, and with
    * `allPackagesLocal` the packages the documents define.
    *
    * A path one index names twice is one document only among several indexes, as it was
    * before a single index was ever read twice.
    */
  private def scanned(
      indexes: NonEmptyList[Input],
      maxFrameBytes: Int,
      allPackagesLocal: Boolean
  ): IO[Scan] = {
    val several = indexes.tail.nonEmpty
    indexes
      .foldLeftM(Scanned(Vector.empty, Map.empty, Set.empty)) { (state, input) =>
        named(input, several)(scanOne(input, maxFrameBytes, allPackagesLocal, state))
      }
      .map(read =>
        Scan(
          read.placements,
          if several then read.counts.filter(_._2 > 1) else Map.empty,
          read.defined
        )
      )
  }

  private def scanOne(
      input: Input,
      maxFrameBytes: Int,
      allPackagesLocal: Boolean,
      state: Scanned
  ): IO[Scanned] =
    input.open.use { in =>
      decoder(in, maxFrameBytes).flatMap { source =>
        // Nothing is written in this pass: what `RawFrames` copies goes nowhere.
        val frames =
          RawFrames(source, CodedOutputStream.newInstance(OutputStream.nullOutputStream()))

        // A document is parsed whole only when its definitions are wanted.
        def read(bytes: Array[Byte]): IO[(String, Set[(String, String)])] =
          if allPackagesLocal then
            parsed(bytes).map(document =>
              (document.getRelativePath, LocalPackages.defined(document))
            )
          else pathOf(bytes).map(_ -> Set.empty)

        def loop(placement: Option[IndexPlacement], state: Scanned): IO[Scanned] =
          frames.next.flatMap {
            case RawFrame.End =>
              placement.fold(fail(ScipIndexError.EmptyIndex))(found =>
                IO.pure(state.copy(placements = state.placements :+ found))
              )
            case RawFrame.Metadata(bytes) =>
              placement match {
                case Some(_) => fail(ScipIndexError.MultipleMetadata)
                case None    =>
                  metadataOf(bytes).flatMap(input.place).flatMap(found => loop(Some(found), state))
              }
            case RawFrame.Document(bytes) =>
              placement match {
                case None        => fail(ScipIndexError.NotAnAggregatedIndex)
                case Some(found) =>
                  read(bytes).flatMap { (path, defined) =>
                    val key = ScipDocument.normalizePath(rebased(found.prefix, path))
                    loop(
                      placement,
                      state.copy(
                        counts = state.counts.updatedWith(key)(seen => Some(seen.getOrElse(0) + 1)),
                        defined = state.defined ++ defined
                      )
                    )
                  }
              }
          }

        loop(None, state)
      }
    }

  /** The second pass over one index: its documents written, or held for the indexes still
    * to come. Its metadata is written if it is the first.
    */
  private def copy(pass: Pass, input: Input, ordinal: Int, state: Copied): IO[Copied] =
    input.open.use { in =>
      decoder(in, pass.maxFrameBytes).flatMap { source =>
        val frames = RawFrames(
          source,
          pass.sink,
          Option.when(pass.scan.local.nonEmpty)(LocalPackages.external(pass.scan.local))
        )

        def loop(opened: Option[Opened], state: Copied): IO[Copied] =
          frames.next.flatMap {
            case RawFrame.End =>
              opened.fold(fail(ScipIndexError.EmptyIndex))(_ => IO.pure(state))
            case RawFrame.Metadata(bytes) =>
              opened match {
                case Some(_) => fail(ScipIndexError.MultipleMetadata)
                case None    =>
                  for {
                    metadata  <- metadataOf(bytes)
                    placement <-
                      pass.scan.placements.lift(ordinal).fold(input.place(metadata))(IO.pure)
                    _    <- IO.whenA(ordinal == 0)(writeMetadata(pass, metadata, bytes))
                    found = Opened(input.name, metadata.tool, placement)
                    next <- loop(Some(found), state.copy(opened = state.opened :+ found))
                  } yield next
              }
            case RawFrame.Document(bytes) =>
              opened match {
                case None        => fail(ScipIndexError.NotAnAggregatedIndex)
                case Some(found) =>
                  document(pass, found, ordinal, bytes, state).flatMap(loop(opened, _))
              }
          }

        loop(None, state)
      }
    }

  /** As it arrived, unless the source root is another directory than the one it names. */
  private def writeMetadata(pass: Pass, metadata: ScipMetadata, bytes: Array[Byte]): IO[Unit] =
    pass.projectRoot.filter(_ != metadata.projectRoot) match {
      case None       => write(pass.sink, Frames.MetadataField, bytes)
      case Some(root) =>
        IO(wire.Metadata.parseFrom(bytes).toBuilder.setProjectRoot(root).build.toByteArray)
          .adaptError(malformed)
          .flatMap(write(pass.sink, Frames.MetadataField, _))
    }

  private def document(
      pass: Pass,
      opened: Opened,
      ordinal: Int,
      bytes: Array[Byte],
      state: Copied
  ): IO[Copied] =
    parsed(bytes).flatMap { document =>
      val path   = document.getRelativePath
      val target = rebased(opened.placement.prefix, path)
      val key    = ScipDocument.normalizePath(target)
      pass.scan.shared.get(key) match {
        case Some(expected) =>
          val parts = state.held.getOrElse(key, Vector.empty) :+ Held(ordinal, bytes)
          if parts.size < expected then IO.pure(state.copy(held = state.held.updated(key, parts)))
          else writeMerged(pass, key, parts, state.copy(held = state.held - key))
        case None =>
          // The bytes it arrived as are only the document while none of its symbols moved.
          val local = LocalPackages.localized(document, pass.scan.local)
          withText(
            opened.placement.texts,
            path,
            target,
            local.getOrElse(document),
            Option.when(local.isEmpty)(bytes)
          ).flatMap { filled =>
            write(pass.sink, Frames.DocumentsField, filled.bytes).as(
              state.wrote(filled.path, filled.outcome)
            )
          }
      }
    }

  /** The documents that name `path`, as one. Its text, if no index carried one, is read
    * once, as the first of them names it.
    */
  private def writeMerged(
      pass: Pass,
      path: String,
      held: Vector[Held],
      state: Copied
  ): IO[Copied] =
    for {
      parts <- held.traverse { part =>
                 for {
                   document <- parsed(part.bytes)
                   opened   <- state.opened
                               .lift(part.index)
                               .liftTo[IO](IllegalStateException(s"no index ${part.index}"))
                   // Before they are merged: two builds' symbols for one definition are
                   // then one symbol, and written once.
                 } yield MergedDocument.Part(
                   opened,
                   LocalPackages.localized(document, pass.scan.local).getOrElse(document)
                 )
               }
      first  <- parts.headOption.liftTo[IO](IllegalStateException(s"nothing names $path"))
      merged <- IO.fromEither(MergedDocument.of(path, first, parts.drop(1)).leftMap(refused))
      filled <- withText(
                  first.index.placement.texts,
                  first.document.getRelativePath,
                  path,
                  merged,
                  None
                )
      _ <- write(pass.sink, Frames.DocumentsField, filled.bytes)
    } yield {
      val wrote = state.wrote(filled.path, filled.outcome)
      if parts.sizeIs > 1 then wrote.copy(summary = wrote.summary.mergedOne) else wrote
    }

  /** `document` with its text, if it has none and `texts` has it, under `target`.
    *
    * `original` is the bytes the document arrived as, when it arrived as one document:
    * they are written back whenever nothing changed.
    */
  private def withText(
      texts: SourceTexts[IO],
      path: String,
      target: String,
      document: wire.Document,
      original: Option[Array[Byte]]
  ): IO[FilledDocument] = {
    def unchanged: Array[Byte] =
      original.filter(_ => target == path).getOrElse(placed(document, target).toByteArray)
    if document.getText.nonEmpty then
      IO.pure(FilledDocument(target, unchanged, FillOutcome.AlreadyPresent))
    else
      texts.read(path).map {
        case SourceLookup.Found(text) =>
          // An empty file has nothing to fill, and proto3 cannot tell an empty `text`
          // from an absent one anyway, so the original bytes already say it.
          val out =
            if text.isEmpty then unchanged
            else placed(document, target).toBuilder.setText(text).build.toByteArray
          FilledDocument(target, out, FillOutcome.Filled)
        case SourceLookup.Missing         => FilledDocument(target, unchanged, FillOutcome.Missing)
        case SourceLookup.Refused(reason) =>
          FilledDocument(target, unchanged, FillOutcome.Refused(reason))
      }
  }

  private def placed(document: wire.Document, target: String): wire.Document =
    if document.getRelativePath == target then document
    else document.toBuilder.setRelativePath(target).build

  /** The files no index named, each as a document of its own (ADR 0033). */
  private def appendUnindexed(
      texts: SourceTexts[IO],
      indexed: Set[String],
      summary: FillSummary,
      sink: CodedOutputStream
  ): IO[FillSummary] =
    texts
      .unindexed(indexed)
      .evalScan(summary) { (acc, file) =>
        file match {
          case UnindexedFile.Text(path, text) =>
            val document = wire.Document.newBuilder.setRelativePath(path).setText(text).build
            write(sink, Frames.DocumentsField, document.toByteArray).as(acc.added)
          case UnindexedFile.Skipped(path, reason) => IO.pure(acc.skipped(path, reason))
        }
      }
      .compile
      .lastOrError

  private def decoder(in: InputStream, maxFrameBytes: Int): IO[CodedInputStream] =
    IO.blocking {
      val coded = CodedInputStream.newInstance(in)
      val _     = coded.setSizeLimit(maxFrameBytes)
      coded
    }

  private def write(sink: CodedOutputStream, field: Int, bytes: Array[Byte]): IO[Unit] =
    IO.blocking(sink.writeByteArray(field, bytes))

  private def metadataOf(bytes: Array[Byte]): IO[ScipMetadata] =
    IO(wire.Metadata.parseFrom(bytes))
      .adaptError(malformed)
      .flatMap(metadata =>
        IO.fromEither(ScipWire.metadata(metadata).left.map(ScipIndexException(_)))
      )

  private def parsed(bytes: Array[Byte]): IO[wire.Document] =
    IO(wire.Document.parseFrom(bytes)).adaptError(malformed).flatTap { document =>
      IO.raiseWhen(document.getRelativePath.isEmpty)(
        ScipIndexException(ScipIndexError.DocumentWithoutPath)
      )
    }

  /** A document's `relative_path`, without parsing the rest of it: the first pass reads
    * every document for this alone.
    */
  private def pathOf(bytes: Array[Byte]): IO[String] =
    IO(relativePath(CodedInputStream.newInstance(bytes), "")).adaptError(malformed).flatTap { path =>
      IO.raiseWhen(path.isEmpty)(ScipIndexException(ScipIndexError.DocumentWithoutPath))
    }

  /** The last `relative_path` of the message wins, as it does for the generated parser. */
  @tailrec
  private def relativePath(source: CodedInputStream, found: String): String = {
    val tag = source.readTag()
    if tag == 0 then found
    else if WireFormat.getTagFieldNumber(tag) == wire.Document.RELATIVE_PATH_FIELD_NUMBER &&
      WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_LENGTH_DELIMITED
    then relativePath(source, source.readStringRequireUtf8())
    else {
      val _ = source.skipField(tag)
      relativePath(source, found)
    }
  }

  /** With several indexes, a failure says which one it is about. */
  private def named[A](input: Input, several: Boolean)(work: IO[A]): IO[A] =
    if !several then work
    else
      work.adaptError { case ScipIndexException(error) =>
        refused(MergeRefusal.Unreadable(input.name, error))
      }

  private def refused(refusal: MergeRefusal): ScipIndexMergeException =
    ScipIndexMergeException(refusal)

  private val malformed: PartialFunction[Throwable, Throwable] = {
    case failure: InvalidProtocolBufferException =>
      ScipIndexException(ScipIndexError.Malformed(failure.getMessage))
  }

  private def fail[A](error: ScipIndexError): IO[A] = IO.raiseError(ScipIndexException(error))
}

/** Where one index sits in the tree being uploaded.
  *
  * `prefix` is the directory the index's paths are relative to, as a path from the source
  * root: `/`-separated, and empty when that is the source root itself. `texts` reads a
  * document's text by the path the index gives it.
  */
final case class IndexPlacement(prefix: String, texts: SourceTexts[IO])

/** Why several indexes could not be written as one (ADR 0049). */
enum MergeRefusal {

  /** One of several indexes could not be read. */
  case Unreadable(index: String, error: ScipIndexError)

  /** Two tools claim one file. That is a wrong root, not a cross-build. */
  case DifferentTools(
      path: String,
      first: String,
      firstTool: String,
      other: String,
      otherTool: String
  )

  case DifferentLanguages(
      path: String,
      first: String,
      firstLanguage: String,
      other: String,
      otherLanguage: String
  )

  /** Both indexes carry the file's text, and it is not the same text. */
  case DifferentTexts(path: String, first: String, other: String)

  /** The two count columns in different units, and a document states one. */
  case DifferentEncodings(path: String, first: String, other: String)

  def message: String = this match {
    case Unreadable(index, error)                                 => s"$index: ${error.message}"
    case DifferentTools(path, first, firstTool, other, otherTool) =>
      s"$first ($firstTool) and $other ($otherTool) both name $path. Indexes of two tools " +
        "do not share a file: one of them is rooted somewhere else than it was given " +
        "(`--index <file>=<directory>`)."
    case DifferentLanguages(path, first, firstLanguage, other, otherLanguage) =>
      s"$first and $other both name $path, as ${shown(firstLanguage)} and as " +
        s"${shown(otherLanguage)}. One of them is rooted somewhere else than it was given " +
        "(`--index <file>=<directory>`)."
    case DifferentTexts(path, first, other) =>
      s"$first and $other both name $path, with different text. One of them is rooted " +
        "somewhere else than it was given (`--index <file>=<directory>`), or they were not " +
        "built from the same commit."
    case DifferentEncodings(path, first, other) =>
      s"$first and $other both name $path, and count its columns in different units."
  }

  private def shown(language: String): String =
    if language.isEmpty then "no language" else language
}

/** Carries a [[MergeRefusal]] through `IO`. */
final case class ScipIndexMergeException(refusal: MergeRefusal)
    extends RuntimeException(refusal.message, null, false, false)

/** The documents several indexes have for one path, as one document (ADR 0049).
  *
  * Two builds of a library (two Scala versions, two platforms) compile the same shared
  * sources, and each index names such a file with that build's symbols. The snapshot has
  * the file once, with both:
  *
  *   - an occurrence both have, with the same range, symbol and roles, is written once;
  *   - `local N` is numbered per document and per index (notes §7), so a later index's are
  *     renumbered clear of the ones already there, wherever a symbol is named: an
  *     occurrence, a symbol's own entry, its enclosing symbol, a relationship, a
  *     signature's occurrences;
  *   - a symbol both describe keeps the first description, with the relationships of both.
  *
  * Refused unless the documents are one tool's, in one language, count columns in one
  * unit, and agree on the text where more than one carries it: anything else is two
  * indexes given the same directory by mistake.
  */
private object MergedDocument {

  final case class Part(index: ScipIndexMerge.Opened, document: wire.Document)

  def of(path: String, first: Part, rest: Vector[Part]): Either[MergeRefusal, wire.Document] =
    rest.foldLeft[Either[MergeRefusal, wire.Document]](
      Right(first.document.toBuilder.setRelativePath(path).build)
    )((merged, part) => merged.flatMap(add(path, first, _, part)))

  private def add(
      path: String,
      first: Part,
      merged: wire.Document,
      part: Part
  ): Either[MergeRefusal, wire.Document] = {
    val document = part.document
    val names    = (first.index.name, part.index.name)
    for {
      _ <- Either.cond(
             first.index.tool.name == part.index.tool.name,
             (),
             MergeRefusal.DifferentTools(
               path,
               names._1,
               first.index.tool.name,
               names._2,
               part.index.tool.name
             )
           )
      _ <- Either.cond(
             merged.getLanguage == document.getLanguage,
             (),
             MergeRefusal.DifferentLanguages(
               path,
               names._1,
               merged.getLanguage,
               names._2,
               document.getLanguage
             )
           )
      _ <- Either.cond(
             merged.getPositionEncodingValue == document.getPositionEncodingValue,
             (),
             MergeRefusal.DifferentEncodings(path, names._1, names._2)
           )
      _ <-
        Either.cond(
          merged.getText.isEmpty || document.getText.isEmpty || merged.getText == document.getText,
          (),
          MergeRefusal.DifferentTexts(path, names._1, names._2)
        )
    } yield union(merged, Locals.clearOf(merged, document))
  }

  private def union(merged: wire.Document, other: wire.Document): wire.Document = {
    val seen        = merged.getOccurrencesList.asScala.iterator.map(identityOf).toSet
    val occurrences = other.getOccurrencesList.asScala.filterNot(o => seen(identityOf(o)))
    val described   = other.getSymbolsList.asScala.toVector.groupBy(_.getSymbol)
    val known       = merged.getSymbolsList.asScala.toVector
    val both        = known.map { symbol =>
      described.get(symbol.getSymbol).fold(symbol)(_.foldLeft(symbol)(withRelationshipsOf))
    }
    val named = known.iterator.map(_.getSymbol).toSet
    val added = other.getSymbolsList.asScala.filterNot(symbol => named(symbol.getSymbol))
    merged.toBuilder
      .addAllOccurrences(occurrences.asJava)
      .clearSymbols()
      .addAllSymbols(both.asJava)
      .addAllSymbols(added.asJava)
      .setText(if merged.getText.isEmpty then other.getText else merged.getText)
      .build
  }

  /** What makes two occurrences the same one: range, symbol and roles. One whose range
    * does not decode is only ever the same as itself.
    */
  def identityOf(
      occurrence: wire.Occurrence
  ): Either[wire.Occurrence, (ScipRange, String, Int)] =
    ScipWire.range(occurrence) match {
      case Right(Some(range)) => Right((range, occurrence.getSymbol, occurrence.getSymbolRoles))
      case _                  => Left(occurrence)
    }

  def withRelationshipsOf(
      symbol: wire.SymbolInformation,
      other: wire.SymbolInformation
  ): wire.SymbolInformation = {
    val known = symbol.getRelationshipsList.asScala.toSet
    val added = other.getRelationshipsList.asScala.filterNot(known).distinct
    if added.isEmpty then symbol else symbol.toBuilder.addAllRelationships(added.asJava).build
  }
}

/** The `local N` symbols of a document (notes §7), wherever it names one. */
private object Locals {

  /** `document` with its locals numbered from one past the highest of `taken`'s. */
  def clearOf(taken: wire.Document, document: wire.Document): wire.Document = {
    val by = highest(taken) + 1
    if by == 0 || highest(document) < 0 then document else shifted(document, by)
  }

  /** `-1` for a document that names none. */
  private def highest(document: wire.Document): Int =
    Renaming.symbolsOf(document).flatMap(idOf).maxOption.getOrElse(-1)

  private def idOf(symbol: String): Option[Int] =
    if !symbol.startsWith("local ") then None
    else
      ScipSymbol.parse(symbol) match {
        case Right(ScipSymbol.Local(_, id)) => Some(id)
        case _                              => None
      }

  private def shifted(document: wire.Document, by: Int): wire.Document =
    Renaming.document(document, symbol => idOf(symbol).fold(symbol)(id => s"local ${id + by}"))
}

/** A document's symbols under other names, wherever it names one: an occurrence, a symbol's
  * own entry, its enclosing symbol, a relationship, a signature's occurrences.
  */
private object Renaming {

  def symbolsOf(document: wire.Document): Iterator[String] =
    document.getOccurrencesList.asScala.iterator.map(_.getSymbol) ++
      document.getSymbolsList.asScala.iterator.flatMap(symbolsOf)

  def symbolsOf(symbol: wire.SymbolInformation): Iterator[String] =
    Iterator(symbol.getSymbol, symbol.getEnclosingSymbol) ++
      symbol.getRelationshipsList.asScala.iterator.map(_.getSymbol) ++
      symbol.getSignatureDocumentation.getOccurrencesList.asScala.iterator.map(_.getSymbol)

  def occurrence(o: wire.Occurrence, renamed: String => String): wire.Occurrence = {
    val name = renamed(o.getSymbol)
    if name == o.getSymbol then o else o.toBuilder.setSymbol(name).build
  }

  private def relationship(r: wire.Relationship, renamed: String => String): wire.Relationship = {
    val name = renamed(r.getSymbol)
    if name == r.getSymbol then r else r.toBuilder.setSymbol(name).build
  }

  def information(s: wire.SymbolInformation, renamed: String => String): wire.SymbolInformation = {
    val builder = s.toBuilder
      .setSymbol(renamed(s.getSymbol))
      .setEnclosingSymbol(renamed(s.getEnclosingSymbol))
      .clearRelationships()
      .addAllRelationships(s.getRelationshipsList.asScala.map(relationship(_, renamed)).asJava)
    if !s.hasSignatureDocumentation then builder.build
    else {
      val signature = s.getSignatureDocumentation
      builder
        .setSignatureDocumentation(
          signature.toBuilder
            .clearOccurrences()
            .addAllOccurrences(
              signature.getOccurrencesList.asScala.map(occurrence(_, renamed)).asJava
            )
        )
        .build
    }
  }

  def document(document: wire.Document, renamed: String => String): wire.Document =
    document.toBuilder
      .clearOccurrences()
      .addAllOccurrences(document.getOccurrencesList.asScala.map(occurrence(_, renamed)).asJava)
      .clearSymbols()
      .addAllSymbols(document.getSymbolsList.asScala.map(information(_, renamed)).asJava)
      .build
}

/** The packages a repository that publishes nothing defines, written as local packages
  * (ADR 0053).
  *
  * A build can state coordinates for code it never publishes: sbt does for every project,
  * and a module many repositories declare from one template then has the same coordinates
  * in each, over different code. Its symbols are the same strings everywhere, so Horizon
  * joins them. `horizon upload --all-packages-local` says the repository publishes
  * nothing, and each of its packages is then written under its local name
  * (`PackageCoordinates.localName`: `./maven/com.acme/app`), with no version. Horizon
  * reads such a package as it reads the `. .` sentinel (notes §8), which is never joined
  * across repositories (spec §2 step 2), and the name keeps two modules of the repository
  * apart, where the sentinel alone would make one symbol of two classes of one name.
  *
  *   - **Which packages** is decided by the documents' definition occurrences alone, the
  *     rule ingest reads a snapshot's provided packages by: a package, at a version, some
  *     symbol of which a document defines. A `SymbolInformation` or an external symbol
  *     never makes a package local, so a dependency's package stays what it is, and a
  *     relationship to one of its symbols still joins across repositories.
  *   - **Which symbols** is every symbol of those packages, wherever one is named,
  *     `external_symbols` included: a symbol left under its old name would be another
  *     symbol than its own definition.
  *   - The builds of one module share a local name, so two symbols that become one (two
  *     builds defining one class in a shared source) are written once: one occurrence for
  *     a range, symbol and roles, one entry with the relationships of both.
  */
private object LocalPackages {

  private val NoVersion: String = PackageCoordinates.SentinelName

  /** The packages `document` defines a symbol of, as `(name, version)`. Never the sentinel
    * package nor a local one, which are local already.
    */
  def defined(document: wire.Document): Set[(String, String)] =
    document.getOccurrencesList.asScala.iterator
      .filter(occurrence => (occurrence.getSymbolRoles & ScipOccurrence.DefinitionRole) != 0)
      .map(_.getSymbol)
      .distinct
      .flatMap(global)
      .map(symbol => (symbol.packageName, symbol.packageVersion))
      .toSet

  /** `document` with every symbol of the `local` packages under its package's local
    * name; `None` when it names none of them, and is to be written as it arrived.
    */
  def localized(document: wire.Document, local: Set[(String, String)]): Option[wire.Document] =
    if local.isEmpty then None
    else {
      val names = moved(Renaming.symbolsOf(document), local)
      Option.when(names.nonEmpty) {
        val renamed = Renaming.document(document, symbol => names.getOrElse(symbol, symbol))
        once(renamed, names.values.toSet)
      }
    }

  /** One of `Index.external_symbols`, as bytes, the same way; the bytes it arrived as when
    * it names no symbol of the `local` packages.
    */
  def external(local: Set[(String, String)])(bytes: Array[Byte]): Array[Byte] = {
    val symbol = wire.SymbolInformation.parseFrom(bytes)
    val names  = moved(Renaming.symbolsOf(symbol), local)
    if names.isEmpty then bytes
    else
      distinctRelationships(
        Renaming.information(symbol, name => names.getOrElse(name, name))
      ).toByteArray
  }

  private def global(symbol: String): Option[ScipSymbol.Global] =
    ScipSymbol.parse(symbol) match {
      case Right(found: ScipSymbol.Global) if !found.isSentinelPackage => Some(found)
      case _                                                           => None
    }

  /** Each of `symbols` that belongs to a `local` package, with what it is called there. A
    * local package has no version: nothing outside its repository resolves into it by one,
    * and without it a symbol is the same row from one commit to the next.
    */
  private def moved(symbols: Iterator[String], local: Set[(String, String)]): Map[String, String] =
    symbols.distinct.flatMap { text =>
      global(text)
        .filter(symbol => local((symbol.packageName, symbol.packageVersion)))
        .map(symbol =>
          text -> symbol.under(PackageCoordinates.localName(symbol.packageName), NoVersion).text
        )
    }.toMap

  /** `document` with each of the `local` symbols written once where two became one. */
  private def once(document: wire.Document, local: Set[String]): wire.Document = {
    val (occurrences, _) = document.getOccurrencesList.asScala.foldLeft(
      (Vector.empty[wire.Occurrence], Set.empty[Either[wire.Occurrence, (ScipRange, String, Int)]])
    ) { case ((kept, seen), occurrence) =>
      if !local(occurrence.getSymbol) then (kept :+ occurrence, seen)
      else {
        val identity = MergedDocument.identityOf(occurrence)
        if seen(identity) then (kept, seen) else (kept :+ occurrence, seen + identity)
      }
    }
    val (symbols, _) = document.getSymbolsList.asScala.foldLeft(
      (Vector.empty[wire.SymbolInformation], Map.empty[String, Int])
    ) { case ((kept, at), symbol) =>
      at.get(symbol.getSymbol).filter(_ => local(symbol.getSymbol)) match {
        case Some(index) =>
          (kept.updated(index, MergedDocument.withRelationshipsOf(kept(index), symbol)), at)
        case None =>
          (kept :+ symbol, at.updatedWith(symbol.getSymbol)(_.orElse(Some(kept.size))))
      }
    }
    document.toBuilder
      .clearOccurrences()
      .addAllOccurrences(occurrences.asJava)
      .clearSymbols()
      .addAllSymbols(symbols.map(distinctRelationships).asJava)
      .build
  }

  private def distinctRelationships(symbol: wire.SymbolInformation): wire.SymbolInformation = {
    val relationships = symbol.getRelationshipsList.asScala.toVector
    val distinct      = relationships.distinct
    if distinct.sizeIs == relationships.size then symbol
    else symbol.toBuilder.clearRelationships().addAllRelationships(distinct.asJava).build
  }
}
