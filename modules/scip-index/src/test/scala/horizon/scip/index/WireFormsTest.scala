package horizon.scip.index

import com.google.protobuf.UnknownFieldSet
import org.scip_code.scip as wire

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InputStream}
import scala.annotation.nowarn
import scala.jdk.CollectionConverters.*

/** The cases a real scip-java index cannot produce, assembled from the same generated
  * classes the aggregator writes with.
  *
  * Two kinds of case live here. The first is **upstream SCIP**: the packed `range` field
  * that scip-go, scip-typescript and rust-analyzer emit, which our fork never writes
  * (notes §6) and which the reader supports anyway so those indexers cost nothing later
  * (spec §1, scope of v1). The second is **malformed input** — and these matter more than
  * they look, because every one of them is a way to end up with a snapshot that is
  * confidently wrong instead of absent.
  */
class WireFormsTest extends munit.FunSuite:

  test("upstream's packed 3-element range decodes as a single line"):
    val document = read(metadata, documentOf("Foo.java", packedRange(Seq(4, 2, 9))))
    assertEquals(document.occurrences.head.range, ScipRange(4, 2, 4, 9))

  test("upstream's packed 4-element range decodes as a span"):
    val document = read(metadata, documentOf("Foo.java", packedRange(Seq(4, 2, 7, 1))))
    assertEquals(document.occurrences.head.range, ScipRange(4, 2, 7, 1))

  test("a packed enclosing range decodes too"):
    val occurrence = withPackedEnclosingRange(packedRange(Seq(4, 2, 9)), Seq(4, 0, 12, 1))
    val document = read(metadata, documentOf("Foo.java", occurrence))
    assertEquals(document.occurrences.head.enclosingRange, Some(ScipRange(4, 0, 12, 1)))

  test("the typed oneof wins over a packed field, if an indexer ever writes both"):
    // Our fork's own reader treats the typed form as authoritative and the packed field
    // as vestigial (notes §6). Agreeing with it is cheaper than deciding which is right.
    val occurrence = packedRange(Seq(1, 1, 1)).toBuilder
      .setSingleLineRange(wire.SingleLineRange.newBuilder.setLine(8).setStartCharacter(2).setEndCharacter(5))
      .build
    val document = read(metadata, documentOf("Foo.java", occurrence))
    assertEquals(document.occurrences.head.range, ScipRange(8, 2, 8, 5))

  test("an occurrence with no range at all fails the snapshot, loudly"):
    // scip-java throws here; so do we, in effect. Dropping the occurrence would cost one
    // position its navigation, and a user cannot tell that apart from Horizon being wrong.
    val bare = wire.Occurrence.newBuilder.setSymbol("scip-java maven . . Foo#bar().").build
    assertEquals(
      readError(metadata, documentOf("Foo.java", bare)),
      ScipIndexError.UnreadableRange(
        path = "Foo.java",
        occurrenceIndex = 0,
        symbol = "scip-java maven . . Foo#bar().",
        detail = "no typed range and no packed range"
      )
    )

  test("a packed range of the wrong arity names the position it was at"):
    val error = readError(metadata, documentOf("Foo.java", packedRange(Seq(1, 2))))
    error match
      case ScipIndexError.UnreadableRange(path, at, _, detail) =>
        assertEquals(path, "Foo.java")
        assertEquals(at, 0)
        assertEquals(detail, "packed range has 2 values, expected 3 or 4")
      case other => fail(s"expected UnreadableRange, got $other")

  test("a document with no relative_path is refused"):
    assertEquals(
      readError(metadata, documentOf("", packedRange(Seq(0, 0, 1)))),
      ScipIndexError.DocumentWithoutPath
    )

  test("documents keep their position in the stream when one fails"):
    // The failing document is the third, and the error must not be reported as if the
    // first one were broken.
    val reader = open(
      metadata,
      documentOf("A.java", packedRange(Seq(0, 0, 1))),
      documentOf("B.java", packedRange(Seq(1, 0, 1))),
      documentOf("C.java", wire.Occurrence.newBuilder.setSymbol("local 0").build)
    )
    assertEquals(reader.nextDocument().map(_.map(_.relativePath)), Right(Some("A.java")))
    assertEquals(reader.nextDocument().map(_.map(_.relativePath)), Right(Some("B.java")))
    assertEquals(
      reader.nextDocument().left.toOption.map(_.message),
      Some("C.java: occurrence 0 of `local 0` has no readable range (no typed range and no packed range)")
    )

  test("a failure is terminal rather than something a caller can read past"):
    // After a parse error the cursor is somewhere inside a message, and bytes from there
    // can still decode into something — so "keep calling and skip the bad one" would
    // collect plausible garbage. The error has to stick.
    val reader = open(
      metadata,
      documentOf("A.java", wire.Occurrence.newBuilder.setSymbol("local 0").build),
      documentOf("B.java", packedRange(Seq(1, 0, 1)))
    )
    val first = reader.nextDocument()
    assert(first.isLeft, s"expected a failure on A.java, got $first")
    assertEquals(reader.nextDocument(), first)
    assertEquals(reader.nextDocument(), first)

  test("a second Metadata message means two indexes were concatenated"):
    val reader = open(metadata, documentOf("A.java", packedRange(Seq(0, 0, 1))), metadata)
    assertEquals(reader.nextDocument().map(_.map(_.relativePath)), Right(Some("A.java")))
    assertEquals(reader.nextDocument().left.toOption, Some(ScipIndexError.MultipleMetadata))

  test("an index with no messages at all is named as such"):
    assertEquals(
      ScipIndexReader.open(ByteArrayInputStream(Array.empty)).left.toOption,
      Some(ScipIndexError.EmptyIndex)
    )

  test("a metadata-only index is valid and simply has no documents"):
    // `scip-java aggregate --allow-empty-index` produces exactly this.
    assertEquals(open(metadata).nextDocument(), Right(None))

  test("end of stream keeps reporting end of stream"):
    val reader = open(metadata, documentOf("A.java", packedRange(Seq(0, 0, 1))))
    assertEquals(reader.nextDocument().map(_.map(_.relativePath)), Right(Some("A.java")))
    assertEquals(reader.nextDocument(), Right(None))
    assertEquals(reader.nextDocument(), Right(None))

  test("external_symbols are counted rather than parsed (notes §2)"):
    val populated = wire.Index.newBuilder
      .addExternalSymbols(wire.SymbolInformation.newBuilder.setSymbol("scip-java maven jdk 21 java/lang/String#"))
      .build
    val reader = open(metadata, populated, documentOf("A.java", packedRange(Seq(0, 0, 1))))
    assertEquals(reader.nextDocument().map(_.map(_.relativePath)), Right(Some("A.java")))
    assertEquals(reader.externalSymbolCount, 1)

  test("an unknown top-level field is skipped, not refused"):
    // The schema is versioned by someone else. Refusing an index because it grew a field
    // we have no use for would take a working repository's navigation away over nothing.
    val future = wire.Index.newBuilder
      .setUnknownFields(
        UnknownFieldSet.newBuilder
          .addField(99, UnknownFieldSet.Field.newBuilder.addVarint(7).build)
          .build
      )
      .build
    val reader = open(metadata, future, documentOf("A.java", packedRange(Seq(0, 0, 1))))
    assertEquals(reader.nextDocument().map(_.map(_.relativePath)), Right(Some("A.java")))

  test("garbage in the middle of the stream is a parse failure, not a short read"):
    val bytes = ByteArrayOutputStream()
    metadata.writeTo(bytes)
    documentOf("A.java", packedRange(Seq(0, 0, 1))).writeTo(bytes)
    bytes.write(Array[Byte](0x12, 0x7f, 0x01))  // field 2, length 127, one byte of payload
    val reader = ScipIndexReader.open(ByteArrayInputStream(bytes.toByteArray)) match
      case Right(reader) => reader
      case Left(error)   => fail(error.message)
    assertEquals(reader.nextDocument().map(_.map(_.relativePath)), Right(Some("A.java")))
    assert(
      reader.nextDocument().left.toOption.exists(_.isInstanceOf[ScipIndexError.Malformed]),
      "truncated payload was not reported as malformed"
    )

  test("proto3's absent-or-empty strings become None"):
    // Every field read this way is nullable in Postgres (spec §3), and an empty display
    // name is not a display name.
    val occurrence = packedRange(Seq(0, 0, 1))
    val document = wire.Index.newBuilder
      .addDocuments(
        wire.Document.newBuilder
          .setRelativePath("A.java")
          .addOccurrences(occurrence)
          .addSymbols(wire.SymbolInformation.newBuilder.setSymbol("scip-java maven . . A#").setKind(wire.SymbolInformation.Kind.Class))
      )
      .build
    val read = this.read(metadata, document)
    assertEquals(read.language, None)
    assertEquals(read.text, None)
    val symbol = read.symbols.head
    assertEquals(symbol.displayName, None)
    assertEquals(symbol.signature, None)
    assertEquals(symbol.enclosingSymbol, None)
    assertEquals(symbol.documentation, Vector.empty)

  test("an unrecognised kind number survives ingest (notes §14)"):
    // The enum has ~105 sparse, aliased values and a newer indexer will add more. Mapping
    // through the generated enum would collapse an unknown number to UNRECOGNIZED and
    // lose it; spec §3 stores the number for exactly this reason.
    val document = wire.Index.newBuilder
      .addDocuments(
        wire.Document.newBuilder
          .setRelativePath("A.java")
          .addOccurrences(packedRange(Seq(0, 0, 1)))
          .addSymbols(wire.SymbolInformation.newBuilder.setSymbol("scip-java maven . . A#").setKindValue(31337))
      )
      .build
    assertEquals(read(metadata, document).symbols.head.kindNum, 31337)

  private val metadata: wire.Index =
    wire.Index.newBuilder
      .setMetadata(
        wire.Metadata.newBuilder
          .setProjectRoot("file:///tmp/repo/")
          .setToolInfo(wire.ToolInfo.newBuilder.setName("scip-upstream").setVersion("0.1.0"))
      )
      .build

  /** The packed fields are `[deprecated = true]` in the fork's schema — writing them is
    * how we stand in for an upstream indexer that knows nothing about the typed oneofs.
    */
  @nowarn("msg=deprecated")
  private def packedRange(values: Seq[Int]): wire.Occurrence =
    wire.Occurrence.newBuilder
      .setSymbol("upstream/Foo#")
      .addAllRange(values.map(Integer.valueOf).asJava)
      .build

  @nowarn("msg=deprecated")
  private def withPackedEnclosingRange(o: wire.Occurrence, values: Seq[Int]): wire.Occurrence =
    o.toBuilder.addAllEnclosingRange(values.map(Integer.valueOf).asJava).build

  private def documentOf(path: String, occurrences: wire.Occurrence*): wire.Index =
    wire.Index.newBuilder
      .addDocuments(
        wire.Document.newBuilder.setRelativePath(path).addAllOccurrences(occurrences.asJava)
      )
      .build

  /** Concatenated, independently serialized `Index` messages — the aggregator's own
    * output shape (notes §1, `ScipWriter.emitTyped`).
    */
  private def streamOf(indexes: wire.Index*): InputStream =
    val bytes = ByteArrayOutputStream()
    indexes.foreach(_.writeTo(bytes))
    ByteArrayInputStream(bytes.toByteArray)

  private def open(indexes: wire.Index*): ScipIndexReader =
    ScipIndexReader.open(streamOf(indexes*)) match
      case Right(reader) => reader
      case Left(error)   => fail(s"open failed: ${error.message}")

  private def read(indexes: wire.Index*): ScipDocument =
    open(indexes*).nextDocument() match
      case Right(Some(document)) => document
      case Right(None)           => fail("no document in the stream")
      case Left(error)           => fail(s"read failed: ${error.message}")

  private def readError(indexes: wire.Index*): ScipIndexError =
    open(indexes*).nextDocument() match
      case Left(error) => error
      case Right(ok)   => fail(s"expected a failure, got $ok")
