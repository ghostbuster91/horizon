package horizon.scip.index

import java.io.InputStream

import scala.annotation.{nowarn, tailrec}
import scala.jdk.CollectionConverters.*

import com.google.protobuf.{CodedInputStream, InvalidProtocolBufferException, WireFormat}
import org.scip_code.scip as wire

/** Reads an aggregated `index.scip` one document at a time.
  *
  * `index.scip` is **not one protobuf message**. The aggregator writes a metadata-only
  * `Index`, then one `Index` per `Document`, each serialized independently and
  * concatenated (notes §1). Protobuf's repeated-field merge semantics mean the whole file
  * still parses as a single `Index` — which is a trap, because that materializes every
  * document of a possibly-hundreds-of-megabyte index at once (notes §10). So this reader
  * walks the **top-level fields** itself and parses one sub-message at a time: peak memory
  * scales with the largest document (~13 KB in a real index), not with the file.
  *
  * Shape of the API: [[ScipIndexReader.open]] consumes the leading metadata and only then
  * hands back a reader, so there is no way to hold a reader whose snapshot identity is
  * unknown — and no ordering rule for a caller to get wrong. Documents are then pulled
  * with [[nextDocument]].
  *
  * Document order is **nondeterministic**: shards are aggregated in parallel (notes §1).
  * Nothing downstream may depend on it.
  *
  * Not thread-safe — it is a cursor over a stream. Ingest processes one index per job.
  */
final class ScipIndexReader private (val metadata: ScipMetadata, frames: Frames) {

  private var failure = Option.empty[ScipIndexError]

  /** The next document, or [[None]] at end of stream.
    *
    * A failure is **terminal**: every later call repeats it. After a parse error the
    * cursor sits somewhere inside a message, and bytes read from there can still happen
    * to decode — so a caller that kept going could collect plausible garbage out of a
    * corrupt index. Making the error stick means the only reachable outcomes are "all of
    * the documents" and "a named failure", which are the two spec §4 actually handles.
    */
  def nextDocument(): Either[ScipIndexError, Option[ScipDocument]] =
    failure match {
      case Some(error) => Left(error)
      case None        =>
        val result = frames
          .next()
          .flatMap {
            case Frame.Document(document) => ScipWire.document(document).map(Some(_))
            case Frame.End                => Right(None)
            case Frame.Metadata(_)        => Left(ScipIndexError.MultipleMetadata)
          }
        result match {
          case Left(error) =>
            failure = Some(error)
            Left(error)
          case document => document
        }
    }

  /** How many `external_symbols` entries went past — always 0 for our indexer (notes §2).
    *
    * The field is skipped rather than parsed, because the entire premise of Horizon is
    * that it is empty and the join has to be done by us (spec §1). Counting it costs
    * nothing and turns "notes §2 has gone stale" into something ingest can log, which is
    * better than a silent behaviour change in a dependency we do not control.
    */
  def externalSymbolCount: Int = frames.externalSymbolCount
}

object ScipIndexReader {

  /** Reads the leading metadata-only `Index` and returns a cursor over the documents.
    *
    * Does not close `in`; the caller owns it.
    */
  def open(in: InputStream): Either[ScipIndexError, ScipIndexReader] = {
    val frames = Frames(CodedInputStream.newInstance(in))
    frames
      .next()
      .flatMap {
        case Frame.Metadata(metadata) =>
          Right(new ScipIndexReader(ScipWire.metadata(metadata), frames))
        case Frame.Document(_) => Left(ScipIndexError.NotAnAggregatedIndex)
        case Frame.End         => Left(ScipIndexError.EmptyIndex)
      }
  }

  /** Reads the whole index into memory.
    *
    * For tests and small indexes. Ingest must use [[open]] and [[ScipIndexReader.nextDocument]]
    * — the point of the streaming walk is defeated by holding every document at once.
    */
  def readAll(in: InputStream): Either[ScipIndexError, ScipIndex] =
    open(in).flatMap { reader =>
      drain(reader, Vector.empty)
        .map(documents => ScipIndex(reader.metadata, documents, reader.externalSymbolCount))
    }

  @tailrec
  private def drain(
      reader: ScipIndexReader,
      collected: Vector[ScipDocument]
  ): Either[ScipIndexError, Vector[ScipDocument]] =
    reader.nextDocument() match {
      case Right(Some(document)) => drain(reader, collected :+ document)
      case Right(None)           => Right(collected)
      case Left(error)           => Left(error)
    }
}

/** One top-level field of the message stream. */
private enum Frame {
  case Metadata(value: wire.Metadata)
  case Document(value: wire.Document)
  case End
}

/** The top-level walk over the concatenated `Index` messages (notes §1).
  *
  * Only the framing is read by hand. The messages themselves go through the generated
  * classes, so the one thing this loop has to know about the schema is which top-level
  * field is which.
  */
private final class Frames(source: CodedInputStream) {
  private var external = 0

  def externalSymbolCount: Int = external

  def next(): Either[ScipIndexError, Frame] = ScipWire.catching(scan())

  /** Skips whatever is not a message we read, and stops at the first one that is.
    *
    * Recursive rather than a loop with two mutable cursors: the only thing that changes
    * between steps is the decoder's own position, which belongs to the decoder.
    */
  @tailrec
  private def scan(): Frame = {
    val tag = source.readTag()
    if (tag == 0) Frame.End
    else {
      val frame =
        WireFormat.getTagFieldNumber(tag) match {
          case Frames.MetadataField =>
            Some(Frame.Metadata(wire.Metadata.parseFrom(source.readByteArray())))
          case Frames.DocumentsField =>
            Some(Frame.Document(wire.Document.parseFrom(source.readByteArray())))
          case Frames.ExternalSymbolsField =>
            external += 1
            val _ = source.skipField(tag)
            None
          // An unknown top-level field is skipped rather than refused: the schema is
          // versioned by someone else, and refusing to ingest an index because it grew a
          // field we have no use for would be the worst possible failure mode.
          case _ =>
            val _ = source.skipField(tag)
            None
        }

      // `setSizeLimit` is a budget on *total* bytes read, not per message, and it defaults
      // to Int.MaxValue — so without this an index larger than 2 GiB would fail partway
      // through for no reason that looks like the real one. Rebasing the counter after each
      // top-level message makes the cap per-document instead. Only sound at the top level,
      // where no `pushLimit` is active.
      source.resetSizeCounter()

      frame match {
        case Some(found) => found
        case None        => scan()
      }
    }
  }
}

private object Frames {
  // scip.proto: Index { metadata = 1, documents = 2, external_symbols = 3 }
  private[index] val MetadataField: Int        = 1
  private[index] val DocumentsField: Int       = 2
  private[index] val ExternalSymbolsField: Int = 3
}

/** Wire → domain, and the only place in Horizon that sees a generated protobuf class.
  *
  * The generated classes come from the fork's own published schema
  * (`org.scip-code:scip-java-bindings`) rather than a vendored proto or hand-written field
  * numbers: the typed ranges and `Signature` are fork extensions (notes §6, §14), so
  * matching them by hand would be a guess checkable only against the bytes we happen to
  * have, and an indexer schema change would arrive as silent misreads instead of a
  * version bump. Mapping at this boundary buys two things: nothing downstream depends on
  * protobuf, and the fields we deliberately drop (notes §3) are dropped exactly once.
  */
private object ScipWire {

  /** Turns protobuf's parse failures into values, and leaves transport failures alone.
    *
    * `InvalidProtocolBufferException` says the bytes are wrong, which no retry will fix;
    * truncation arrives this way too. An `IOException` from the underlying stream says
    * the *fetch* failed, which a retry may well fix, so it propagates untouched
    * (see [[ScipIndexError]]).
    */
  def catching[A](read: => A): Either[ScipIndexError, A] =
    try Right(read)
    catch case e: InvalidProtocolBufferException => Left(ScipIndexError.Malformed(e.getMessage))

  def metadata(m: wire.Metadata): ScipMetadata =
    ScipMetadata(
      projectRoot = m.getProjectRoot,
      tool = ToolInfo(m.getToolInfo.getName, m.getToolInfo.getVersion)
    )

  def document(document: wire.Document): Either[ScipIndexError, ScipDocument] = {
    val path = document.getRelativePath
    for {
      _           <- Either.cond(path.nonEmpty, (), ScipIndexError.DocumentWithoutPath)
      occurrences <- traverse(document.getOccurrencesList.asScala.toVector.zipWithIndex) {
                       (wireOccurrence, at) => occurrence(path, at, wireOccurrence)
                     }
    } yield ScipDocument(
      relativePath = path,
      language = optional(document.getLanguage),
      occurrences = occurrences,
      symbols = document.getSymbolsList.asScala.toVector.map(symbolInformation),
      text = optional(document.getText)
    )
  }

  /** Stops at the first occurrence that will not decode, because a document missing one
    * position is a document whose navigation is wrong rather than incomplete — see
    * [[ScipIndexError.UnreadableRange]].
    */
  private def traverse[A, B](
      values: Vector[A]
  )(f: A => Either[ScipIndexError, B]): Either[ScipIndexError, Vector[B]] =
    values.foldLeft[Either[ScipIndexError, Vector[B]]](Right(Vector.empty)) { (acc, value) =>
      for {
        done   <- acc
        mapped <- f(value)
      } yield done :+ mapped
    }

  private def occurrence(
      path: String,
      at: Int,
      o: wire.Occurrence
  ): Either[ScipIndexError, ScipOccurrence] = {
    def fail(detail: String) =
      Left(ScipIndexError.UnreadableRange(path, at, o.getSymbol, detail))

    range(o) match {
      case Left(detail)   => fail(detail)
      case Right(None)    => fail("no typed range and no packed range")
      case Right(Some(r)) =>
        enclosingRange(o) match {
          case Left(detail)    => fail(s"enclosing range: $detail")
          case Right(nullable) =>
            Right(ScipOccurrence(r, o.getSymbol, o.getSymbolRoles, nullable))
        }
    }
  }

  /** Our fork writes one of the two typed `oneof`s and never the packed field; its own
    * reader throws on an untyped occurrence (notes §6).
    *
    * The packed form is still accepted, in both its 3- and 4-element spellings, because
    * that is upstream SCIP's only encoding — it costs these few lines and makes
    * scip-go/scip-typescript indexes readable the day someone wants them (spec §1, scope).
    *
    * The fork marks `range` and `enclosing_range` `[deprecated = true]`, hence the
    * suppression: reading a deprecated field is the point here, not an oversight. The day
    * the fork *removes* them this stops compiling, which is the right way to find out.
    */
  @nowarn("msg=deprecated")
  private def range(o: wire.Occurrence): Either[String, Option[ScipRange]] =
    if o.hasSingleLineRange then Right(Some(singleLine(o.getSingleLineRange)))
    else if o.hasMultiLineRange then Right(Some(multiLine(o.getMultiLineRange)))
    else packed(o.getRangeList)

  @nowarn("msg=deprecated")
  private def enclosingRange(o: wire.Occurrence): Either[String, Option[ScipRange]] =
    if o.hasSingleLineEnclosingRange then Right(Some(singleLine(o.getSingleLineEnclosingRange)))
    else if o.hasMultiLineEnclosingRange then Right(Some(multiLine(o.getMultiLineEnclosingRange)))
    else packed(o.getEnclosingRangeList)

  private def singleLine(r: wire.SingleLineRange): ScipRange =
    ScipRange(r.getLine, r.getStartCharacter, r.getLine, r.getEndCharacter)

  private def multiLine(r: wire.MultiLineRange): ScipRange =
    ScipRange(r.getStartLine, r.getStartCharacter, r.getEndLine, r.getEndCharacter)

  private def packed(values: java.util.List[Integer]): Either[String, Option[ScipRange]] =
    values.asScala.toVector.map(_.intValue) match {
      case Vector()               => Right(None)
      case Vector(sl, sc, ec)     => Right(Some(ScipRange(sl, sc, sl, ec)))
      case Vector(sl, sc, el, ec) => Right(Some(ScipRange(sl, sc, el, ec)))
      case other                  => Left(s"packed range has ${other.size} values, expected 3 or 4")
    }

  private def symbolInformation(s: wire.SymbolInformation): SymbolInformation =
    SymbolInformation(
      symbol = s.getSymbol,
      // `getKindValue`, not `getKind`: the numeric value is what Horizon stores, and an
      // unrecognised number must survive ingest rather than collapse to UNRECOGNIZED
      // (notes §14, spec §3).
      kindNum = s.getKindValue,
      displayName = optional(s.getDisplayName),
      documentation = s.getDocumentationList.asScala.toVector,
      signature =
        if s.hasSignatureDocumentation then optional(s.getSignatureDocumentation.getText) else None,
      enclosingSymbol = optional(s.getEnclosingSymbol),
      relationships = s.getRelationshipsList.asScala.toVector.map(relationship)
    )

  private def relationship(r: wire.Relationship): Relationship =
    Relationship(
      symbol = r.getSymbol,
      isReference = r.getIsReference,
      isImplementation = r.getIsImplementation,
      isTypeDefinition = r.getIsTypeDefinition,
      isDefinition = r.getIsDefinition
    )

  /** proto3 has no presence on scalar strings, so "absent" and "empty" are the same
    * bytes. Both become [[None]]: every field read this way is one Horizon stores as
    * nullable, and an empty display name is not a display name.
    */
  private def optional(value: String): Option[String] =
    if value.isEmpty then None else Some(value)
}
