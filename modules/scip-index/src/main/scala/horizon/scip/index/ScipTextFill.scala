package horizon.scip.index

import java.io.{InputStream, OutputStream}

import scala.annotation.tailrec

import cats.effect.IO
import com.google.protobuf.{
  CodedInputStream,
  CodedOutputStream,
  InvalidProtocolBufferException,
  UnknownFieldSet,
  WireFormat
}
import org.scip_code.scip as wire

/** Fills in `Document.text` from somewhere other than the indexer (ADR 0014).
  *
  * Indexers embed source text only partially (notes §4), and Horizon takes contents from
  * the index and nowhere else, so `horizon upload` runs this over the index before
  * sending it, with the CI checkout as the [[SourceTexts]].
  *
  * The copy changes nothing but the text it fills in:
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
  * So the output never loses a field, and filling an index that needs nothing gives back
  * the same bytes.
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

  private[index] def fill(in: InputStream, out: OutputStream, maxFrameBytes: Int)(
      sources: ScipMetadata => IO[SourceTexts[IO]]
  ): IO[FillSummary] =
    IO.blocking {
      val coded = CodedInputStream.newInstance(in)
      val _     = coded.setSizeLimit(maxFrameBytes)
      (coded, CodedOutputStream.newInstance(out))
    }.flatMap { (source, sink) =>
      val frames = RawFrames(source, sink)

      def loop(state: FillState): IO[FillSummary] =
        frames.next.flatMap {
          case RawFrame.End =>
            state match {
              case FillState.Start               => fail(ScipIndexError.EmptyIndex)
              case FillState.Filling(_, summary) => IO.blocking(sink.flush()).as(summary)
            }
          case RawFrame.Metadata(bytes) =>
            state match {
              case FillState.Start =>
                for {
                  metadata <- IO(wire.Metadata.parseFrom(bytes)).adaptError(malformed)
                  checked  <-
                    IO.fromEither(ScipWire.metadata(metadata).left.map(ScipIndexException(_)))
                  texts   <- sources(checked)
                  _       <- frames.write(Frames.MetadataField, bytes)
                  summary <- loop(FillState.Filling(texts, FillSummary.empty))
                } yield summary
              case FillState.Filling(_, _) => fail(ScipIndexError.MultipleMetadata)
            }
          case RawFrame.Document(bytes) =>
            state match {
              case FillState.Start                   => fail(ScipIndexError.NotAnAggregatedIndex)
              case FillState.Filling(texts, summary) =>
                for {
                  filled <- fillDocument(texts, bytes)
                  _      <- frames.write(Frames.DocumentsField, filled.bytes)
                  result <-
                    loop(FillState.Filling(texts, summary.add(filled.path, filled.outcome)))
                } yield result
            }
        }

      loop(FillState.Start)
    }

  private def fillDocument(texts: SourceTexts[IO], bytes: Array[Byte]): IO[FilledDocument] =
    for {
      document <- IO(wire.Document.parseFrom(bytes)).adaptError(malformed)
      path      = document.getRelativePath
      _        <- IO.raiseWhen(path.isEmpty)(ScipIndexException(ScipIndexError.DocumentWithoutPath))
      filled   <-
        if document.getText.nonEmpty then
          IO.pure(FilledDocument(path, bytes, FillOutcome.AlreadyPresent))
        else
          texts.read(path).map {
            case SourceLookup.Found(text) =>
              // An empty file has nothing to fill, and proto3 cannot tell an empty `text`
              // from an absent one anyway, so the original bytes already say it.
              val out =
                if text.isEmpty then bytes else document.toBuilder.setText(text).build.toByteArray
              FilledDocument(path, out, FillOutcome.Filled)
            case SourceLookup.Missing         => FilledDocument(path, bytes, FillOutcome.Missing)
            case SourceLookup.Refused(reason) =>
              FilledDocument(path, bytes, FillOutcome.Refused(reason))
          }
    } yield filled

  private val malformed: PartialFunction[Throwable, Throwable] = {
    case failure: InvalidProtocolBufferException =>
      ScipIndexException(ScipIndexError.Malformed(failure.getMessage))
  }

  private def fail[A](error: ScipIndexError): IO[A] = IO.raiseError(ScipIndexException(error))
}

/** Where [[ScipTextFill]] reads a document's text from.
  *
  * `F[_]` because the CLI's implementation reads files while tests use a map.
  */
trait SourceTexts[F[_]] {

  /** The text of the file at `relativePath`, as the index names it. */
  def read(relativePath: String): F[SourceLookup]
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

/** The totals of one fill. The paths are kept so that the CLI can name what is missing. */
final case class FillSummary(
    filled: Int,
    alreadyPresent: Int,
    missing: Vector[String],
    refused: Vector[(String, String)]
) {

  def documents: Int = filled + alreadyPresent + missing.size + refused.size

  def add(path: String, outcome: FillOutcome): FillSummary =
    outcome match {
      case FillOutcome.Filled          => copy(filled = filled + 1)
      case FillOutcome.AlreadyPresent  => copy(alreadyPresent = alreadyPresent + 1)
      case FillOutcome.Missing         => copy(missing = missing :+ path)
      case FillOutcome.Refused(reason) => copy(refused = refused :+ (path -> reason))
    }
}

object FillSummary {
  val empty: FillSummary = FillSummary(0, 0, Vector.empty, Vector.empty)
}

private final case class FilledDocument(path: String, bytes: Array[Byte], outcome: FillOutcome)

private enum FillState {
  case Start
  case Filling(texts: SourceTexts[IO], summary: FillSummary)
}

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
  */
private final class RawFrames(source: CodedInputStream, sink: CodedOutputStream) {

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
          case _                     =>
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
