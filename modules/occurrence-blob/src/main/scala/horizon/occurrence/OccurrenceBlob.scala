package horizon.occurrence

import com.github.luben.zstd.Zstd
import scodec.bits.ByteVector
import scodec.codecs.*
import scodec.{Attempt, Codec}

import horizon.scip.index.{Relationship, ScipOccurrence, ScipRange, SymbolInformation}

/** Tier 2 of spec §3: one document's occurrences, re-encoded against a per-document
  * symbol dictionary and zstd-compressed.
  *
  * This is the format that keeps the dataset affordable. A naive `occurrence` table is
  * what kills designs like this — tens of millions of rows per large snapshot, almost all
  * uninteresting individually — so Postgres keeps one coarse posting per
  * `(symbol, document)` and the precise ranges live here, fetched only when a file is
  * opened or a reference group is expanded.
  *
  * **These bytes are persisted.** The framing is therefore pinned by a test, and changing
  * it means bumping [[FormatVersion]] and re-ingesting: there is no in-place upgrade, and
  * a blob that outlives its reader must be recognisable as such rather than
  * misinterpreted — hence a magic number and a version byte in front, outside the
  * compressed payload where they can be read without decompressing anything.
  *
  * The body is one scodec [[Codec]], which buys more than conformity to house style. The
  * encoder and the decoder become a single description rather than two that have to be
  * read against each other — the usual way a format goes subtly wrong is that one side
  * grows a field the other does not. And a corrupt blob fails inside the codec rather than
  * inside a loop: an absurd element count runs out of bits and returns an error, so the
  * read path cannot be induced to allocate for four billion occurrences, which spec §6
  * cares about because this path is reachable from a request.
  *
  * What is *not* here: anything derivable from Postgres. No path, no snapshot id, no
  * global symbol metadata. The blob is addressed by `document.occurrence_blob_uri` and
  * read in the context of the row that names it, so repeating that context would be bytes
  * spent on making the two copies disagree later.
  */
object OccurrenceBlob {

  /** `HZOB` — Horizon occurrence blob. */
  val Magic: ByteVector = ByteVector.encodeAscii("HZOB").fold(throw _, identity)

  /** Version 3 sorts `locals` by symbol before encoding, for deterministic bytes
    * regardless of indexer iteration order (ones 2 and earlier wrote them in whatever
    * order `document.symbols` happened to list them). Version 2 is the scodec framing;
    * version 1 was a hand-rolled protobuf-varint one.
    *
    * The bump follows the rule this file states rather than arguing an exception to it:
    * two framings that both answer to the same version number is exactly the ambiguity
    * the byte is here to prevent.
    */
  val FormatVersion: Byte = 3

  /** Stored uncompressed when compression does not pay — which happens, because a
    * two-occurrence file's zstd frame is larger than its payload.
    */
  private val CodecRaw: Int = 0

  /** zstd at its default level. Spec §3 names zstd; the level is deliberately left at the
    * default until there is a real corpus to measure, since trading ingest CPU for storage
    * is a decision that wants numbers and we have a 26-file test index.
    */
  private val CodecZstd: Int = 1

  private val HeaderSize: Long = Magic.size + 1 + 1 + 4

  /** Hard ceiling on the uncompressed body a blob header may claim. Guards the read path
    * against a corrupt or malicious 4-byte `payloadSize` triggering `OutOfMemoryError` in
    * `Zstd.decompress` before any bytes are even validated.
    */
  val MaxUncompressedBytes: Int = 64 * 1024 * 1024

  def encode(contents: OccurrenceBlobContents): ByteVector = {
    val payload    = body(contents)
    val compressed = ByteVector.view(Zstd.compress(payload.toArray))

    val (codec, stored) =
      if (compressed.size < payload.size) (CodecZstd, compressed) else (CodecRaw, payload)

    // The uncompressed length is in the header because zstd wants the output size up
    // front, and a reader that knows it allocates once instead of growing a buffer.
    Magic ++
      ByteVector(FormatVersion, codec.toByte) ++
      ByteVector.fromInt(payload.size.toInt) ++
      stored
  }

  def decode(blob: ByteVector): Either[OccurrenceBlobError, OccurrenceBlobContents] =
    for {
      header   <- readHeader(blob)
      payload  <- decompress(header)
      wire     <- decodeBody(payload)
      contents <- wire.contents
    } yield contents

  /** For the JDBC and object-store boundaries, which both hand over an array. */
  def decode(blob: Array[Byte]): Either[OccurrenceBlobError, OccurrenceBlobContents] =
    decode(ByteVector.view(blob))

  /** The uncompressed framing, which is what [[FormatVersion]] actually versions.
    *
    * Visible to the tests so they can pin it: compression is an envelope and a zstd
    * upgrade may legitimately change the stored bytes, but a change *here* is a change to
    * persisted data and has to break a test.
    */
  private[occurrence] def body(contents: OccurrenceBlobContents): ByteVector = {
    val dictionary = SymbolDictionary.build(contents)
    // `require` is honest here: encoding can only fail through a bug in this file, and
    // there is no caller-level recovery for "we cannot serialize our own data".
    WireBody.codec.encode(WireBody.of(contents, dictionary)).require.bytes
  }

  private def readHeader(blob: ByteVector): Either[OccurrenceBlobError, Header] =
    if (blob.size < HeaderSize) Left(OccurrenceBlobError.Malformed("shorter than a header"))
    else if (blob.take(Magic.size) != Magic) Left(OccurrenceBlobError.NotABlob)
    else {
      val version = blob(Magic.size) & 0xff
      if (version != (FormatVersion & 0xff)) Left(OccurrenceBlobError.UnsupportedVersion(version))
      else
        Right(
          Header(
            codec = blob(Magic.size + 1) & 0xff,
            payloadSize = blob.slice(Magic.size + 2, HeaderSize).toInt(),
            stored = blob.drop(HeaderSize)
          )
        )
    }

  private def decompress(header: Header): Either[OccurrenceBlobError, ByteVector] =
    if (header.payloadSize < 0 || header.payloadSize > MaxUncompressedBytes)
      Left(
        OccurrenceBlobError.Malformed(
          s"uncompressed payload size ${header.payloadSize} outside 0..$MaxUncompressedBytes"
        )
      )
    else
      header.codec match {
        case CodecRaw =>
          if (header.stored.size != header.payloadSize.toLong)
            Left(
              OccurrenceBlobError.Malformed(
                s"raw payload size ${header.stored.size} does not match header ${header.payloadSize}"
              )
            )
          else Right(header.stored)
        case CodecZstd =>
          if (header.stored.isEmpty)
            Left(OccurrenceBlobError.Malformed("empty zstd payload"))
          else {
            val compressed = header.stored.toArray
            // zstd-jni signals corruption by exception; everything else here returns a value,
            // so this is where that boundary is crossed.
            try {
              val frameSize = Zstd.getFrameContentSize(compressed)
              if (frameSize >= 0 && frameSize != header.payloadSize.toLong)
                Left(
                  OccurrenceBlobError.Malformed(
                    s"zstd frame size $frameSize does not match header ${header.payloadSize}"
                  )
                )
              else {
                val decoded = Zstd.decompress(compressed, header.payloadSize)
                if (decoded.length != header.payloadSize)
                  Left(
                    OccurrenceBlobError.Malformed(
                      s"zstd decoded ${decoded.length} bytes, expected ${header.payloadSize}"
                    )
                  )
                else Right(ByteVector.view(decoded))
              }
            } catch {
              case failure: Exception =>
                Left(OccurrenceBlobError.Malformed(s"zstd: ${failure.getMessage}"))
            }
          }
        case other => Left(OccurrenceBlobError.UnsupportedCodec(other))
      }

  private def decodeBody(payload: ByteVector): Either[OccurrenceBlobError, WireBody] =
    WireBody.codec.complete.decodeValue(payload.bits) match {
      case Attempt.Successful(wire) => Right(wire)
      case Attempt.Failure(error)   =>
        Left(OccurrenceBlobError.Malformed(error.messageWithContext))
    }

  private final case class Header(codec: Int, payloadSize: Int, stored: ByteVector)

  /** The same bit order as `symbol_relationship.flags` in spec §3's DDL, so a relationship
    * means one thing whether it was stored in Postgres or in a blob.
    */
  private[occurrence] def packFlags(relationship: Relationship): Int =
    (if (relationship.isReference) 1 else 0) |
      (if (relationship.isImplementation) 2 else 0) |
      (if (relationship.isTypeDefinition) 4 else 0) |
      (if (relationship.isDefinition) 8 else 0)

  private[occurrence] def unpackFlags(symbol: String, flags: Int): Relationship =
    Relationship(
      symbol = symbol,
      isReference = (flags & 1) != 0,
      isImplementation = (flags & 2) != 0,
      isTypeDefinition = (flags & 4) != 0,
      isDefinition = (flags & 8) != 0
    )
}

/** A range as stored: positions relative to something the decoder already knows.
  *
  * The deltas are a pure transformation of the ranges rather than state threaded through
  * an encoder, which is what lets the codec be a plain description of bytes.
  */
private final case class WireRange(
    startLineDelta: Int,
    startCharacter: Int,
    lineSpan: Int,
    endCharacter: Int
)

private object WireRange {

  /** `vint` throughout, including for the delta that can be negative: scodec spends five
    * bytes on a negative rather than two, and the negatives here are 33 enclosing ranges
    * out of 249 in a real index — not worth a second encoding to get wrong.
    */
  val codec: Codec[WireRange] = (vint :: vint :: vint :: vint).as[WireRange]

  def of(range: ScipRange, base: Int): WireRange =
    WireRange(
      startLineDelta = range.startLine - base,
      startCharacter = range.startCharacter,
      lineSpan = range.endLine - range.startLine,
      endCharacter = range.endCharacter
    )

  def toRange(wire: WireRange, base: Int): ScipRange = {
    val startLine = base + wire.startLineDelta
    ScipRange(startLine, wire.startCharacter, startLine + wire.lineSpan, wire.endCharacter)
  }
}

private final case class WireOccurrence(
    range: WireRange,
    symbolRef: Int,
    roles: Int,
    enclosing: Option[WireRange]
)

private object WireOccurrence {
  val codec: Codec[WireOccurrence] =
    (WireRange.codec :: vint :: vint :: optional(bool(8), WireRange.codec)).as[WireOccurrence]
}

private final case class WireLocal(
    symbolRef: Int,
    kindNum: Int,
    displayName: Option[String],
    signature: Option[String],
    documentation: Vector[String],
    enclosingRef: Option[Int],
    relationships: Vector[(Int, Int)]
)

private object WireLocal {
  private val string: Codec[String]                 = variableSizeBytes(vint, utf8)
  private val optionalString: Codec[Option[String]] = optional(bool(8), string)

  val codec: Codec[WireLocal] =
    (vint ::
      vint ::
      optionalString ::
      optionalString ::
      vectorOfN(vint, string) ::
      optional(bool(8), vint) ::
      vectorOfN(vint, vint :: vint)).as[WireLocal]
}

/** The whole uncompressed payload as one value.
  *
  * Holding the dictionary and the rows together is what makes the codec a single
  * description: the symbol strings appear once, and everything after them refers to them
  * by index — see [[SymbolDictionary]] for why that is the biggest storage win available.
  */
private final case class WireBody(
    symbols: Vector[String],
    occurrences: Vector[WireOccurrence],
    locals: Vector[WireLocal]
) {

  /** Resolves the indices back to symbols, failing the whole blob if one is out of range.
    *
    * A blob with a flipped bit must not resolve to whatever symbol that index happens to
    * hit, which is why this is an `Either` fold rather than a lookup with a default.
    */
  def contents: Either[OccurrenceBlobError, OccurrenceBlobContents] = {
    val dictionary = SymbolDictionary.of(symbols)
    for {
      decoded <- decodeOccurrences(dictionary)
      locals  <- decodeLocals(dictionary)
    } yield OccurrenceBlobContents(decoded, locals)
  }

  /** The fold carries the previous start line, because that is what the next delta is
    * relative to; the enclosing range's base is the occurrence's own start line.
    */
  private def decodeOccurrences(
      dictionary: SymbolDictionary
  ): Either[OccurrenceBlobError, Vector[ScipOccurrence]] =
    occurrences
      .foldLeft[Either[OccurrenceBlobError, (Vector[ScipOccurrence], Int)]](
        Right((Vector.empty, 0))
      ) {
        case (Left(error), _)            => Left(error)
        case (Right((done, base)), wire) =>
          dictionary.symbolAt(wire.symbolRef).map { symbol =>
            val range      = WireRange.toRange(wire.range, base)
            val occurrence = ScipOccurrence(
              range = range,
              symbol = symbol,
              symbolRoles = wire.roles,
              enclosingRange = wire.enclosing.map(WireRange.toRange(_, range.startLine))
            )
            (done :+ occurrence, range.startLine)
          }
      }
      .map((decoded, _) => decoded)

  private def decodeLocals(
      dictionary: SymbolDictionary
  ): Either[OccurrenceBlobError, Vector[SymbolInformation]] =
    locals.foldLeft[Either[OccurrenceBlobError, Vector[SymbolInformation]]](Right(Vector.empty)) {
      case (Left(error), _)    => Left(error)
      case (Right(done), wire) =>
        for {
          symbol    <- dictionary.symbolAt(wire.symbolRef)
          enclosing <- WireBody.traverse(wire.enclosingRef)(dictionary.symbolAt)
          edges     <- WireBody.traverse(wire.relationships) { (ref, flags) =>
                     dictionary.symbolAt(ref).map(OccurrenceBlob.unpackFlags(_, flags))
                   }
        } yield done :+ SymbolInformation(
          symbol = symbol,
          kindNum = wire.kindNum,
          displayName = wire.displayName,
          documentation = wire.documentation,
          signature = wire.signature,
          enclosingSymbol = enclosing,
          relationships = edges
        )
    }
}

private object WireBody {

  val codec: Codec[WireBody] =
    (vectorOfN(vint, variableSizeBytes(vint, utf8)) ::
      vectorOfN(vint, WireOccurrence.codec) ::
      vectorOfN(vint, WireLocal.codec)).as[WireBody]

  def of(contents: OccurrenceBlobContents, dictionary: SymbolDictionary): WireBody = {
    val canonical = OccurrenceBlobContents.canonical(contents.occurrences)

    // Start lines are non-decreasing after the canonical sort, so each delta is almost
    // always 0 or 1 — one byte per occurrence instead of a four-figure line number. The
    // scan carries the base forward rather than mapping each occurrence independently.
    val wireOccurrences = canonical
      .scanLeft((Option.empty[WireOccurrence], 0)) { case ((_, base), occurrence) =>
        val wire = WireOccurrence(
          range = WireRange.of(occurrence.range, base),
          symbolRef = dictionary.ref(occurrence.symbol),
          roles = occurrence.symbolRoles,
          enclosing = occurrence.enclosingRange.map(WireRange.of(_, occurrence.range.startLine))
        )
        (Some(wire), occurrence.range.startLine)
      }
      .flatMap((wire, _) => wire)

    WireBody(
      symbols = dictionary.symbols,
      occurrences = wireOccurrences,
      // Sorted, like `occurrences` above: `document.symbols` is whatever order the
      // indexer emitted, and that order is not pinned by anything — leaving it as-is
      // would make this document's bytes depend on indexer iteration order instead of
      // only on its contents.
      locals = contents.localSymbols.sortBy(_.symbol).map { local =>
        WireLocal(
          symbolRef = dictionary.ref(local.symbol),
          kindNum = local.kindNum,
          displayName = local.displayName,
          signature = local.signature,
          documentation = local.documentation,
          enclosingRef = local.enclosingSymbol.map(dictionary.ref),
          // Locals do carry relationships — 5 of 75 in the test index — so dropping them
          // here would silently lose find-implementations on an anonymous class.
          relationships = local.relationships.map { relationship =>
            (dictionary.ref(relationship.symbol), OccurrenceBlob.packFlags(relationship))
          }
        )
      }
    )
  }

  /** `Either`-collecting traversals, spelled out rather than pulled in: this module has no
    * cats dependency and does not need one for two folds.
    */
  private[occurrence] def traverse[A, E, B](
      values: Vector[A]
  )(f: A => Either[E, B]): Either[E, Vector[B]] =
    values.foldLeft[Either[E, Vector[B]]](Right(Vector.empty)) { (acc, value) =>
      for {
        done   <- acc
        mapped <- f(value)
      } yield done :+ mapped
    }

  private[occurrence] def traverse[A, E, B](
      value: Option[A]
  )(f: A => Either[E, B]): Either[E, Option[B]] =
    value.fold[Either[E, Option[B]]](Right(None))(f(_).map(Some(_)))
}
