package horizon.scip.index

import java.io.InputStream

import scala.annotation.{nowarn, tailrec}
import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Ref}
import com.google.protobuf.{CodedInputStream, InvalidProtocolBufferException, WireFormat}
import fs2.Stream
import org.scip_code.scip as wire

/** Reads an aggregated `index.scip` as a stream of documents.
  *
  * `index.scip` is **not one protobuf message**. The aggregator writes a metadata-only
  * `Index`, then one `Index` per `Document`, each serialized independently and
  * concatenated (notes §1). Protobuf's repeated-field merge semantics mean the whole file
  * still parses as a single `Index` — which is a trap, because that materializes every
  * document of a possibly-hundreds-of-megabyte index at once (notes §10). So this reader
  * walks the **top-level fields** itself and parses one sub-message at a time: peak memory
  * scales with the largest document (~13 KB in a real index), not with the file.
  *
  * The documents arrive as an `fs2.Stream`, which is what reading a file should look like
  * and what removes the two pieces of state an earlier pull-cursor version needed: a
  * caller cannot read past the end, and a parse failure terminates the stream instead of
  * being latched so that later calls repeat it. The one piece of mutable state left is
  * protobuf's own decoder, which is a Java object with a position; it is created inside
  * [[open]], never escapes, and every read of it happens in `IO.blocking`.
  *
  * Document order is **nondeterministic**: shards are aggregated in parallel (notes §1).
  * Nothing downstream may depend on it.
  */
object ScipIndexReader {

  /** Hard per-frame ceiling on any single top-level protobuf message (metadata, document,
    * or skipped unknown field). `CodedInputStream` resets its size counter after every
    * top-level frame, so this bounds peak single-frame allocation without capping total
    * index size. Large enough for a 64 MiB source file plus its occurrences and symbols.
    */
  val MaxFrameBytes: Int = 128 * 1024 * 1024

  /** Reads the leading metadata-only `Index`, then hands back the documents as a stream.
    *
    * Metadata first, and in `IO` rather than in the stream, because it is the snapshot's
    * identity (spec §4): there is no useful way to process documents without it, and a
    * stream of "metadata, then documents" would make every consumer re-derive that.
    *
    * Does not close `in`; the caller owns it.
    */
  def open(in: InputStream): IO[ScipIndexSource] =
    open(in, MaxFrameBytes)

  private[index] def open(in: InputStream, maxFrameBytes: Int): IO[ScipIndexSource] =
    for {
      external <- Ref.of[IO, Int](0)
      frames   <- IO.blocking {
                  val coded = CodedInputStream.newInstance(in)
                  val _     = coded.setSizeLimit(maxFrameBytes)
                  Frames(coded, external)
                }
      first    <- frames.next
      metadata <- first match {
                    case Frame.Metadata(metadata) =>
                      IO.fromEither(ScipWire.metadata(metadata).left.map(ScipIndexException(_)))
                    case Frame.Document(_) => fail(ScipIndexError.NotAnAggregatedIndex)
                    case Frame.End         => fail(ScipIndexError.EmptyIndex)
                  }
    } yield ScipIndexSource(metadata, documents(frames), external.get)

  /** Reads the whole index into memory.
    *
    * For tests and small indexes. Ingest consumes [[ScipIndexSource.documents]] directly —
    * the point of the streaming walk is defeated by holding every document at once.
    */
  def readAll(in: InputStream): IO[ScipIndex] =
    open(in).flatMap { source =>
      for {
        documents <- source.documents.compile.toVector
        external  <- source.externalSymbolCount
      } yield ScipIndex(source.metadata, documents, external)
    }

  private def documents(frames: Frames): Stream[IO, ScipDocument] =
    Stream.repeatEval(frames.next.flatMap(document)).unNoneTerminate

  private def document(frame: Frame): IO[Option[ScipDocument]] =
    frame match {
      case Frame.Document(document) =>
        IO.fromEither(ScipWire.document(document).left.map(ScipIndexException(_))).map(Some(_))
      case Frame.End         => IO.none
      case Frame.Metadata(_) => fail(ScipIndexError.MultipleMetadata)
    }

  private def fail[A](error: ScipIndexError): IO[A] = IO.raiseError(ScipIndexException(error))
}

/** An opened index: the snapshot's identity, and its documents.
  *
  * [[externalSymbolCount]] is an `IO` because it is only meaningful once the stream has
  * been drained — it counts what went past, and nothing has gone past yet when this value
  * is handed over.
  */
final case class ScipIndexSource(
    metadata: ScipMetadata,
    documents: Stream[IO, ScipDocument],
    externalSymbolCount: IO[Int]
)

/** Carries a [[ScipIndexError]] through `IO` and through a stream.
  *
  * The errors stay a sealed enum rather than becoming exception types: ingest matches on
  * them to decide what to record (spec §4), and that is a decision over a closed set.
  */
final case class ScipIndexException(error: ScipIndexError)
    extends RuntimeException(error.message, null, false, false)

/** One top-level field of the message stream. */
private enum Frame {
  case Metadata(value: wire.Metadata)
  case Document(value: wire.Document)
  case End
}

/** The top-level walk over the concatenated `Index` messages (notes §1).
  *
  * Only the framing is read by hand. The messages themselves go through the generated
  * classes, so the one thing this walk has to know about the schema is which top-level
  * field is which.
  */
private final class Frames(source: CodedInputStream, external: Ref[IO, Int]) {

  /** The next message, with every `external_symbols` entry in between counted.
    *
    * `IO.blocking` because the decoder reads from the underlying stream, which for an
    * ingest job is a file or an object-store download.
    */
  def next: IO[Frame] =
    IO.blocking(scan(0))
      .adaptError { case failure: InvalidProtocolBufferException =>
        // `InvalidProtocolBufferException` says the bytes are wrong, which no retry will
        // fix; truncation arrives this way too. An `IOException` from the underlying
        // stream says the *fetch* failed, which a retry may well fix, so it propagates
        // untouched (see ScipIndexError).
        ScipIndexException(ScipIndexError.Malformed(failure.getMessage))
      }
      .flatMap { (frame, skipped) =>
        if (skipped == 0) IO.pure(frame) else external.update(_ + skipped).as(frame)
      }

  /** Skips whatever is not a message we read, and stops at the first one that is.
    *
    * The count of skipped `external_symbols` rides along as an accumulator rather than
    * updating anything: the recursion then has no state outside its own arguments and the
    * decoder's position.
    */
  @tailrec
  private def scan(skipped: Int): (Frame, Int) = {
    val tag = source.readTag()
    if (tag == 0) (Frame.End, skipped)
    else {
      val fieldNumber = WireFormat.getTagFieldNumber(tag)
      val wireType    = WireFormat.getTagWireType(tag)
      val frame       =
        fieldNumber match {
          // `readByteArray` below assumes the tag introduced a length-delimited
          // sub-message; a tag claiming field 1 or 2 with any other wire type is not that
          // sub-message; it is corruption (or a field number collision with a schema this
          // reader does not know), and reading on as if it were would desync every field
          // after it rather than fail where the actual problem is.
          case Frames.MetadataField | Frames.DocumentsField
              if wireType != WireFormat.WIRETYPE_LENGTH_DELIMITED =>
            throw InvalidProtocolBufferException.InvalidWireTypeException(
              s"field $fieldNumber: expected a length-delimited message, got wire type $wireType"
            )
          case Frames.MetadataField =>
            Some(Frame.Metadata(wire.Metadata.parseFrom(source.readByteArray())))
          case Frames.DocumentsField =>
            Some(Frame.Document(wire.Document.parseFrom(source.readByteArray())))
          case _ =>
            // Skipped: `external_symbols`, which only the Scala 3 path fills (notes §2) and
            // is counted so that what we drop stays visible rather than silent; and
            // any unknown field, because the schema is versioned by someone else and
            // refusing an index that grew a field we have no use for would be the worst
            // possible failure mode.
            val _ = source.skipField(tag)
            None
        }

      // `setSizeLimit` is a budget on *total* bytes read, not per message, and it defaults
      // to Int.MaxValue — so without this an index larger than 2 GiB would fail partway
      // through for no reason that looks like the real one. Rebasing the counter after each
      // top-level message makes the cap per-document instead. Only sound at the top level,
      // where no `pushLimit` is active.
      source.resetSizeCounter()

      val external = fieldNumber == Frames.ExternalSymbolsField

      frame match {
        case Some(found) => (found, skipped)
        case None        => scan(if (external) skipped + 1 else skipped)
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
private object ScipWire {

  def metadata(m: wire.Metadata): Either[ScipIndexError, ScipMetadata] =
    for {
      _ <- Either.cond(m.getProjectRoot.nonEmpty, (), ScipIndexError.EmptyMetadata("project_root"))
      _ <- Either.cond(
             m.getToolInfo.getName.nonEmpty,
             (),
             ScipIndexError.EmptyMetadata("tool_info.name")
           )
    } yield ScipMetadata(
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

    range(o).flatMap(validated) match {
      case Left(detail)   => fail(detail)
      case Right(None)    => fail("no typed range and no packed range")
      case Right(Some(r)) =>
        enclosingRange(o).flatMap(validated) match {
          case Left(detail)    => fail(s"enclosing range: $detail")
          case Right(nullable) =>
            Right(ScipOccurrence(r, o.getSymbol, o.getSymbolRoles, nullable))
        }
    }
  }

  /** A range the wire let through but that cannot describe any real span of text — a
    * negative position, or an end strictly before its own start — is exactly as unusable
    * for navigation as one this reader could not decode at all, so it is rejected the same
    * way rather than handed downstream to misrender a viewport or crash a line-slicer that
    * assumes `startLine <= endLine`.
    */
  private def validated(range: Option[ScipRange]): Either[String, Option[ScipRange]] =
    range.fold[Either[String, Option[ScipRange]]](Right(None)) { r =>
      if (r.startLine < 0 || r.startCharacter < 0 || r.endLine < 0 || r.endCharacter < 0)
        Left(s"negative position in $r")
      else if (
        r.endLine < r.startLine || (r.endLine == r.startLine && r.endCharacter < r.startCharacter)
      )
        Left(s"end precedes start in $r")
      else Right(Some(r))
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
