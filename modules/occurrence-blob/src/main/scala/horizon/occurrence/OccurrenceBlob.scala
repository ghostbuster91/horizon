package horizon.occurrence

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.US_ASCII

import scala.util.boundary
import scala.util.boundary.break

import com.github.luben.zstd.Zstd
import com.google.protobuf.{CodedInputStream, CodedOutputStream}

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
  * What is *not* here: anything derivable from Postgres. No path, no snapshot id, no
  * global symbol metadata. The blob is addressed by `document.occurrence_blob_uri` and
  * read in the context of the row that names it, so repeating that context would be bytes
  * spent on making the two copies disagree later.
  */
object OccurrenceBlob {

  /** `HZOB` — Horizon occurrence blob. */
  val Magic: Array[Byte] = "HZOB".getBytes(US_ASCII)

  val FormatVersion: Byte = 1

  /** Stored uncompressed when compression does not pay — which happens, because a
    * two-occurrence file's zstd frame is larger than its payload.
    */
  private val CodecRaw: Byte = 0

  /** zstd at its default level. Spec §3 names zstd; the level is deliberately left at the
    * default until there is a real corpus to measure, since trading ingest CPU for storage
    * is a decision that wants numbers and we have a 26-file test index.
    */
  private val CodecZstd: Byte = 1

  private val HeaderSize = Magic.length + 1 + 1 + 4

  def encode(contents: OccurrenceBlobContents): Array[Byte] = {
    val payload    = body(contents)
    val compressed = Zstd.compress(payload)

    val (codec, stored) =
      if compressed.length < payload.length then (CodecZstd, compressed) else (CodecRaw, payload)

    val out = ByteArrayOutputStream(HeaderSize + stored.length)
    out.write(Magic)
    out.write(FormatVersion.toInt)
    out.write(codec.toInt)
    // The uncompressed length, big-endian: zstd needs the output size up front, and a
    // reader that knows it allocates once instead of growing a buffer.
    out.write((payload.length >>> 24) & 0xff)
    out.write((payload.length >>> 16) & 0xff)
    out.write((payload.length >>> 8) & 0xff)
    out.write(payload.length & 0xff)
    out.write(stored)
    out.toByteArray
  }

  def decode(blob: Array[Byte]): Either[OccurrenceBlobError, OccurrenceBlobContents] =
    boundary {
      if blob.length < HeaderSize then
        break(Left(OccurrenceBlobError.Malformed("shorter than a header")))
      if !Magic.indices.forall(index => blob(index) == Magic(index)) then
        break(Left(OccurrenceBlobError.NotABlob))

      val version = blob(Magic.length).toInt
      if version != FormatVersion.toInt then
        break(Left(OccurrenceBlobError.UnsupportedVersion(version)))

      val codec  = blob(Magic.length + 1).toInt
      val offset = Magic.length + 2
      val length =
        ((blob(offset) & 0xff) << 24) | ((blob(offset + 1) & 0xff) << 16) |
          ((blob(offset + 2) & 0xff) << 8) | (blob(offset + 3) & 0xff)
      val stored = blob.slice(HeaderSize, blob.length)

      val payload =
        codec match {
          case c if c == CodecRaw.toInt  => Right(stored)
          case c if c == CodecZstd.toInt =>
            try Right(Zstd.decompress(stored, length))
            catch {
              case failure: Exception =>
                Left(OccurrenceBlobError.Malformed(s"zstd: ${failure.getMessage}"))
            }
          case other => Left(OccurrenceBlobError.UnsupportedCodec(other))
        }

      payload.flatMap(readBody)
    }

  /** The uncompressed framing, which is what [[FormatVersion]] actually versions.
    *
    * Visible to the tests so they can pin it: compression is an envelope and a zstd
    * upgrade may legitimately change the stored bytes, but a change *here* is a change to
    * persisted data and has to break a test.
    */
  private[occurrence] def body(contents: OccurrenceBlobContents): Array[Byte] = {
    val dictionary = SymbolDictionary.build(contents)
    val out        = ByteArrayOutputStream(1024)
    val writer     = CodedOutputStream.newInstance(out)

    writer.writeUInt32NoTag(dictionary.size)
    dictionary.symbols.foreach(writer.writeStringNoTag)

    val occurrences = OccurrenceBlobContents.canonical(contents.occurrences)
    writer.writeUInt32NoTag(occurrences.size)
    var previousLine = 0
    occurrences.foreach { occurrence =>
      val range = occurrence.range
      // Start lines are non-decreasing after the canonical sort, so the delta is
      // unsigned and almost always 0 or 1 — one byte per occurrence instead of a
      // four-figure line number.
      writer.writeUInt32NoTag(range.startLine - previousLine)
      writer.writeUInt32NoTag(range.startCharacter)
      writer.writeUInt32NoTag(range.endLine - range.startLine)
      writer.writeUInt32NoTag(range.endCharacter)
      writer.writeUInt32NoTag(dictionary.ref(occurrence.symbol))
      writer.writeUInt32NoTag(occurrence.symbolRoles)
      writer.writeBoolNoTag(occurrence.enclosingRange.isDefined)
      occurrence.enclosingRange.foreach { enclosing =>
        // Signed: the enclosing construct starts *before* its occurrence whenever the
        // occurrence is a reference inside a method body.
        writer.writeSInt32NoTag(enclosing.startLine - range.startLine)
        writer.writeUInt32NoTag(enclosing.startCharacter)
        writer.writeUInt32NoTag(enclosing.endLine - enclosing.startLine)
        writer.writeUInt32NoTag(enclosing.endCharacter)
      }
      previousLine = range.startLine
    }

    writer.writeUInt32NoTag(contents.localSymbols.size)
    contents.localSymbols.foreach { local =>
      writer.writeUInt32NoTag(dictionary.ref(local.symbol))
      writer.writeUInt32NoTag(local.kindNum)
      writeOptionalString(writer, local.displayName)
      writeOptionalString(writer, local.signature)
      writer.writeUInt32NoTag(local.documentation.size)
      local.documentation.foreach(writer.writeStringNoTag)
      writer.writeBoolNoTag(local.enclosingSymbol.isDefined)
      local.enclosingSymbol.foreach(symbol => writer.writeUInt32NoTag(dictionary.ref(symbol)))
      // Locals do carry relationships — 5 of 75 in the test index — so dropping them
      // here would silently lose find-implementations on an anonymous class.
      writer.writeUInt32NoTag(local.relationships.size)
      local.relationships.foreach { relationship =>
        writer.writeUInt32NoTag(dictionary.ref(relationship.symbol))
        writer.writeUInt32NoTag(packFlags(relationship))
      }
    }

    writer.flush()
    out.toByteArray
  }

  private def readBody(
      payload: Array[Byte]
  ): Either[OccurrenceBlobError, OccurrenceBlobContents] = {
    val reader = CodedInputStream.newInstance(payload)
    try
      boundary {

        /** Reads a count and refuses one the payload cannot possibly contain.
          *
          * Every element costs at least one byte, so a count larger than the remaining
          * payload is a corrupt blob — and without this check it would be a corrupt blob
          * that makes the API allocate a four-billion-element builder before failing.
          * Blobs come from object storage over the network; spec §6 treats the read path
          * as a denial-of-service surface and this is part of it.
          */
        def count(what: String): Int = {
          val value = reader.readUInt32()
          if value < 0 || value > payload.length then
            break(Left(OccurrenceBlobError.Malformed(s"$what count $value exceeds the blob")))
          value
        }

        /** Explicitly sequential, because every read here advances shared decoder state
          * and the line deltas make order load-bearing.
          */
        def times[A](repetitions: Int)(read: => A): Vector[A] = {
          val builder = Vector.newBuilder[A]
          var index   = 0
          while index < repetitions do {
            val _ = builder.addOne(read)
            index += 1
          }
          builder.result()
        }

        val symbols    = times(count("dictionary"))(reader.readString())
        val dictionary = SymbolDictionary.of(symbols)

        def symbolAt(ref: Int): String =
          dictionary.symbolAt(ref) match {
            case Right(symbol) => symbol
            case Left(error)   => break(Left(error))
          }

        var previousLine = 0
        val occurrences  = times(count("occurrence")) {
          val startLine      = previousLine + reader.readUInt32()
          val startCharacter = reader.readUInt32()
          val endLine        = startLine + reader.readUInt32()
          val endCharacter   = reader.readUInt32()
          val symbol         = symbolAt(reader.readUInt32())
          val roles          = reader.readUInt32()
          val enclosing      = Option.when(reader.readBool()) {
            val enclosingStartLine = startLine + reader.readSInt32()
            val enclosingStartChar = reader.readUInt32()
            val enclosingEndLine   = enclosingStartLine + reader.readUInt32()
            ScipRange(enclosingStartLine, enclosingStartChar, enclosingEndLine, reader.readUInt32())
          }
          previousLine = startLine
          ScipOccurrence(
            range = ScipRange(startLine, startCharacter, endLine, endCharacter),
            symbol = symbol,
            symbolRoles = roles,
            enclosingRange = enclosing
          )
        }

        val locals = times(count("local symbol")) {
          val symbol        = symbolAt(reader.readUInt32())
          val kindNum       = reader.readUInt32()
          val displayName   = readOptionalString(reader)
          val signature     = readOptionalString(reader)
          val docs          = times(count("documentation"))(reader.readString())
          val enclosing     = Option.when(reader.readBool())(symbolAt(reader.readUInt32()))
          val relationships = times(count("relationship")) {
            val target = symbolAt(reader.readUInt32())
            unpackFlags(target, reader.readUInt32())
          }
          SymbolInformation(
            symbol = symbol,
            kindNum = kindNum,
            displayName = displayName,
            documentation = docs,
            signature = signature,
            enclosingSymbol = enclosing,
            relationships = relationships
          )
        }

        if !reader.isAtEnd then
          break(Left(OccurrenceBlobError.Malformed("trailing bytes after the last local")))
        Right(OccurrenceBlobContents(occurrences, locals))
      }
    catch {
      case failure: java.io.IOException =>
        Left(OccurrenceBlobError.Malformed(Option(failure.getMessage).getOrElse(failure.toString)))
    }
  }

  private def writeOptionalString(writer: CodedOutputStream, value: Option[String]): Unit = {
    writer.writeBoolNoTag(value.isDefined)
    value.foreach(writer.writeStringNoTag)
  }

  private def readOptionalString(reader: CodedInputStream): Option[String] =
    Option.when(reader.readBool())(reader.readString())

  /** The same bit order as `symbol_relationship.flags` in spec §3's DDL, so a relationship
    * means one thing whether it was stored in Postgres or in a blob.
    */
  private def packFlags(relationship: Relationship): Int =
    (if relationship.isReference then 1 else 0) |
      (if relationship.isImplementation then 2 else 0) |
      (if relationship.isTypeDefinition then 4 else 0) |
      (if relationship.isDefinition then 8 else 0)

  private def unpackFlags(symbol: String, flags: Int): Relationship =
    Relationship(
      symbol = symbol,
      isReference = (flags & 1) != 0,
      isImplementation = (flags & 2) != 0,
      isTypeDefinition = (flags & 4) != 0,
      isDefinition = (flags & 8) != 0
    )
}
