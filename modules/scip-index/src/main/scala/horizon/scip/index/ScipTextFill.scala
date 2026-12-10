package horizon.scip.index

import java.io.{InputStream, OutputStream}

import scala.annotation.tailrec

import cats.data.NonEmptyList
import cats.effect.{IO, Resource}
import com.google.protobuf.{
  CodedInputStream,
  CodedOutputStream,
  InvalidProtocolBufferException,
  UnknownFieldSet,
  WireFormat
}
import fs2.Stream

/** Fills in `Document.text` from somewhere other than the indexer (ADR 0014), and adds
  * the files the indexer did not index (ADR 0033).
  *
  * Indexers embed source text only partially (notes §4), and Horizon takes contents from
  * the index and nowhere else, so `horizon upload` runs this over the index before
  * sending it, with the CI checkout as the [[SourceTexts]].
  *
  * The copy changes nothing but the text it fills in, and what it appends:
  *
  *   - `metadata`, and a document that already has text or whose text could not be
  *     found, are written back as the exact bytes they arrived as.
  *   - Every other top-level field (`external_symbols`, anything a future schema adds) is
  *     copied without being interpreted: decoded generically and re-encoded with the same
  *     tag and value. That is byte-identical for anything protobuf-java wrote, which
  *     includes scip-java's aggregator; another encoder's non-canonical varints would
  *     come out canonical, with the same values.
  *   - Only a filled document is re-serialized through the generated classes, which keep
  *     fields they do not know as unknown fields.
  *
  *   - After the last frame, every file [[SourceTexts.unindexed]] names is appended as a
  *     `documents` frame of its own: a path and text, no occurrences, no symbols, no
  *     language. A repeated field may be appended to in both layouts below.
  *
  * So the output never loses a field, and filling an index that needs nothing, from sources
  * with nothing to add, gives back the same bytes.
  *
  * Both layouts work: scip-java's stream of concatenated `Index` messages (notes §1) and
  * the single `Index` message upstream indexers write. Both are the same sequence of
  * top-level fields, with `metadata` first (protobuf writes fields in field-number order).
  *
  * Memory scales with the largest document, as in [[ScipIndexReader]]. Malformed input
  * fails with the reader's own [[ScipIndexError]]s, so an index the fill accepts is one
  * the reader would not reject for its framing.
  */
object ScipTextFill {

  /** Copies the index from `in` to `out`, filling in missing text from what `sources`
    * builds out of the index's metadata.
    *
    * `sources` receives the metadata because `Document.relative_path` is relative to
    * `Metadata.project_root`, which is only known once the first message has been read.
    *
    * Neither stream is closed; the caller owns both. `out` is flushed before returning.
    */
  def fill(in: InputStream, out: OutputStream)(
      sources: ScipMetadata => IO[SourceTexts[IO]]
  ): IO[FillSummary] =
    fill(in, out, ScipIndexReader.MaxFrameBytes)(sources)

  /** One index merged with nothing ([[ScipIndexMerge]]): it stays where it is rooted, its
    * metadata is written back as it arrived, and its own sources say which files it does
    * not name and which of its files git does not track.
    */
  private[index] def fill(in: InputStream, out: OutputStream, maxFrameBytes: Int)(
      sources: ScipMetadata => IO[SourceTexts[IO]]
  ): IO[FillSummary] =
    ScipIndexMerge
      .run(
        NonEmptyList.one(
          ScipIndexMerge.Input(
            name = "index.scip",
            open = Resource.pure(in),
            place = metadata => sources(metadata).map(IndexPlacement("", _))
          )
        ),
        out,
        maxFrameBytes,
        projectRoot = None,
        checkout = _.head.texts
      )
      .map(_.summary)
}

/** Where [[ScipTextFill]] reads a document's text from.
  *
  * `F[_]` because the CLI's implementation reads files while tests use a map.
  */
trait SourceTexts[F[_]] {

  /** The text of the file at `relativePath`, as the index names it. */
  def read(relativePath: String): F[SourceLookup]

  /** The files to upload that the index does not name (ADR 0033), with paths relative to
    * the same project root as the index's own. `indexed` is every `relative_path` the
    * index named, verbatim.
    */
  def unindexed(indexed: Set[String]): Stream[F, UnindexedFile]

  /** The paths of `indexed` that git does not track at the commit (ADR 0046): the files the
    * build wrote, generated sources above all, which no code host has a page for. Each is
    * normalized as `document.relative_path` is ([[ScipDocument.normalizePath]]).
    *
    * `None` when nothing can be said, there being no commit to ask: never an empty set,
    * which says that every indexed file is tracked.
    */
  def untracked(indexed: Set[String]): F[Option[Set[String]]]
}

/** A file [[SourceTexts.unindexed]] found that the index does not name. */
enum UnindexedFile {

  /** Uploaded as a document of its own, with this text and nothing else. */
  case Text(relativePath: String, text: String)

  /** Not uploaded: no text to show (binary, empty, or over the size limit). */
  case Skipped(relativePath: String, reason: String)
}

/** What a [[SourceTexts]] found for one path. */
enum SourceLookup {
  case Found(text: String)

  /** No such file. The document is uploaded without text. */
  case Missing

  /** The file exists, or might, but must not be read: a path leaving the source root, for
    * one (ADR 0014). The document is uploaded without text.
    */
  case Refused(reason: String)
}

/** What [[ScipTextFill.fill]] did to each document. */
enum FillOutcome {
  case Filled
  case AlreadyPresent
  case Missing
  case Refused(reason: String)
}

/** The totals of one fill. The paths are kept so that the CLI can name what is missing.
  *
  * `unindexed` counts the files appended because the index did not name them (ADR 0033);
  * `skipped` keeps the ones that were not, with why. `untracked` is what
  * [[SourceTexts.untracked]] said of the indexed files, sorted (ADR 0046).
  *
  * A document several indexes named ([[merged]]) counts once, as the one document it is
  * written as.
  */
final case class FillSummary(
    filled: Int,
    alreadyPresent: Int,
    missing: Vector[String],
    refused: Vector[(String, String)],
    unindexed: Int,
    skipped: Vector[(String, String)],
    untracked: Option[Vector[String]] = None,
    /** Documents written as one because several indexes named their path (ADR 0049). */
    merged: Int = 0
) {

  /** The documents the index itself had. */
  def documents: Int = filled + alreadyPresent + missing.size + refused.size

  def added: FillSummary = copy(unindexed = unindexed + 1)

  def mergedOne: FillSummary = copy(merged = merged + 1)

  def skipped(path: String, reason: String): FillSummary =
    copy(skipped = skipped :+ (path -> reason))

  def add(path: String, outcome: FillOutcome): FillSummary =
    outcome match {
      case FillOutcome.Filled          => copy(filled = filled + 1)
      case FillOutcome.AlreadyPresent  => copy(alreadyPresent = alreadyPresent + 1)
      case FillOutcome.Missing         => copy(missing = missing :+ path)
      case FillOutcome.Refused(reason) => copy(refused = refused :+ (path -> reason))
    }
}

object FillSummary {
  val empty: FillSummary = FillSummary(0, 0, Vector.empty, Vector.empty, 0, Vector.empty)
}

private final case class FilledDocument(path: String, bytes: Array[Byte], outcome: FillOutcome)

/** One top-level message of the index, still as bytes. */
private enum RawFrame {
  case Metadata(bytes: Array[Byte])
  case Document(bytes: Array[Byte])
  case End
}

/** The top-level walk of [[Frames]], copying instead of skipping.
  *
  * Any field that is neither `metadata` nor `documents` goes straight from `source` to
  * `sink` through an `UnknownFieldSet`, which writes back the tag and value it read. The two
  * fields the fill cares about come back as bytes; the caller writes them back.
  *
  * `externalSymbol`, when there is one, is given each of `external_symbols` as bytes and
  * answers the bytes to write for it (ADR 0053): the one field copied here that names
  * symbols.
  */
private final class RawFrames(
    source: CodedInputStream,
    sink: CodedOutputStream,
    externalSymbol: Option[Array[Byte] => Array[Byte]] = None
) {

  def next: IO[RawFrame] =
    IO.blocking(scan()).adaptError { case failure: InvalidProtocolBufferException =>
      ScipIndexException(ScipIndexError.Malformed(failure.getMessage))
    }

  def write(field: Int, bytes: Array[Byte]): IO[Unit] =
    IO.blocking(sink.writeByteArray(field, bytes))

  @tailrec
  private def scan(): RawFrame = {
    val tag = source.readTag()
    if (tag == 0) RawFrame.End
    else {
      val fieldNumber = WireFormat.getTagFieldNumber(tag)
      val wireType    = WireFormat.getTagWireType(tag)
      val frame       =
        fieldNumber match {
          case Frames.MetadataField | Frames.DocumentsField
              if wireType != WireFormat.WIRETYPE_LENGTH_DELIMITED =>
            throw InvalidProtocolBufferException.InvalidWireTypeException(
              s"field $fieldNumber: expected a length-delimited message, got wire type $wireType"
            )
          case Frames.MetadataField  => Some(RawFrame.Metadata(source.readByteArray()))
          case Frames.DocumentsField => Some(RawFrame.Document(source.readByteArray()))
          case Frames.ExternalSymbolsField
              if externalSymbol.isDefined && wireType == WireFormat.WIRETYPE_LENGTH_DELIMITED =>
            externalSymbol.foreach(rewritten =>
              sink.writeByteArray(fieldNumber, rewritten(source.readByteArray()))
            )
            None
          case _ =>
            // `skipField(tag, sink)` would do this in one call, but is deprecated in favour
            // of exactly this. Either way the value is re-encoded as it was read.
            val field = UnknownFieldSet.newBuilder
            val _     = field.mergeFieldFrom(tag, source)
            field.build.writeTo(sink)
            None
        }
      // Per-message size budget, as in [[Frames]]: without it an index over 2 GiB fails.
      source.resetSizeCounter()
      frame match {
        case Some(found) => found
        case None        => scan()
      }
    }
  }
}
