package horizon.scip.index
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InputStream}

import scala.annotation.nowarn
import scala.jdk.CollectionConverters.*

import com.google.protobuf.UnknownFieldSet
import org.scip_code.scip as wire
import weaver.{Expectations, SimpleIOSuite}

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
object WireFormsSuite extends SimpleIOSuite {

  pureTest("upstream's packed 3-element range decodes as a single line") {
    val document = read(metadata, documentOf("Foo.java", packedRange(Seq(4, 2, 9))))
    expect.same(ScipRange(4, 2, 4, 9), document.occurrences.head.range)
  }

  pureTest("upstream's packed 4-element range decodes as a span") {
    val document = read(metadata, documentOf("Foo.java", packedRange(Seq(4, 2, 7, 1))))
    expect.same(ScipRange(4, 2, 7, 1), document.occurrences.head.range)
  }

  pureTest("a packed enclosing range decodes too") {
    val occurrence = withPackedEnclosingRange(packedRange(Seq(4, 2, 9)), Seq(4, 0, 12, 1))
    val document   = read(metadata, documentOf("Foo.java", occurrence))
    expect.same(Some(ScipRange(4, 0, 12, 1)), document.occurrences.head.enclosingRange)
  }

  pureTest("the typed oneof wins over a packed field, if an indexer ever writes both") {
    // Our fork's own reader treats the typed form as authoritative and the packed field
    // as vestigial (notes §6). Agreeing with it is cheaper than deciding which is right.
    val occurrence = packedRange(Seq(1, 1, 1)).toBuilder
      .setSingleLineRange(
        wire.SingleLineRange.newBuilder.setLine(8).setStartCharacter(2).setEndCharacter(5)
      )
      .build
    val document = read(metadata, documentOf("Foo.java", occurrence))
    expect.same(ScipRange(8, 2, 8, 5), document.occurrences.head.range)
  }

  pureTest("an occurrence with no range at all fails the snapshot, loudly") {
    // scip-java throws here; so do we, in effect. Dropping the occurrence would cost one
    // position its navigation, and a user cannot tell that apart from Horizon being wrong.
    val bare = wire.Occurrence.newBuilder.setSymbol("scip-java maven . . Foo#bar().").build
    expect.same(
      ScipIndexError.UnreadableRange(
        path = "Foo.java",
        occurrenceIndex = 0,
        symbol = "scip-java maven . . Foo#bar().",
        detail = "no typed range and no packed range"
      ),
      readError(metadata, documentOf("Foo.java", bare))
    )
  }

  pureTest("a packed range of the wrong arity names the position it was at") {
    val error = readError(metadata, documentOf("Foo.java", packedRange(Seq(1, 2))))
    error match {
      case ScipIndexError.UnreadableRange(path, at, _, detail) =>
        expect.same("Foo.java", path) and
          expect.same(0, at) and
          expect.same("packed range has 2 values, expected 3 or 4", detail)
      case other => unexpected(s"expected UnreadableRange, got $other")
    }
  }

  pureTest("scalac's backwards range for a right-associative call is read as the operator") {
    // The columns Scala 3.9.0 writes (SemanticDB, copied unchanged into SCIP) for scodec's
    // `::` (notes §6). The two on line 66 are a real `Key.scala`'s, for
    //   `  val codec: Codec[Key] = (utf8_32 :: int32 :: vectorOfN(int32, partCodec)).as[Key]`
    // where the `::`s are at 35-37 and 44-46. The third is a probe's, for
    //   `  val longLeft = (variableSizeBytes(int32, utf8)   ::   int32)`
    // where it is at 51-53, moved to line 67. Each range ends where its operator ends and
    // starts where the receiver starts, however much whitespace lies between.
    val cons     = "scip-java maven maven/org.scodec/scodec-core_3 2.3.3 scodec/Codec.`::`()."
    val consOne  = "scip-java maven maven/org.scodec/scodec-core_3 2.3.3 scodec/Codec.`::`(+1)."
    val document = read(
      metadata,
      documentOf(
        "Key.scala",
        singleLine(cons, 66, 38, 37),
        singleLine(consOne, 66, 47, 46),
        singleLine(consOne, 67, 56, 53)
      )
    )
    expect.same(
      Vector(ScipRange(66, 35, 66, 37), ScipRange(66, 44, 66, 46), ScipRange(67, 51, 67, 53)),
      document.occurrences.map(_.range)
    ) and expect(document.rejected.isEmpty)
  }

  pureTest("a backwards range that is not a right-associative call is dropped, and on record") {
    // Each is backwards in a way scalac's select span does not explain: a name that is not
    // right-associative, a local (which names nothing), a range over two lines, and an
    // operator that would start before the line does.
    val bar   = "scip-java maven . . Foo#bar()."
    val cons  = "scip-java maven . . scodec/Codec.`::`()."
    val cases = Vector(
      singleLine(bar, 3, 9, 4),
      singleLine("local 3", 3, 9, 4),
      wire.Occurrence.newBuilder
        .setSymbol(cons)
        .setMultiLineRange(
          wire.MultiLineRange.newBuilder
            .setStartLine(5)
            .setStartCharacter(2)
            .setEndLine(4)
            .setEndCharacter(7)
        )
        .build,
      singleLine(cons, 0, 4, 1)
    )
    val document = read(metadata, documentOf("Foo.scala", cases*))
    expect(document.occurrences.isEmpty) and expect.same(
      Vector(
        RejectedRange(0, bar, ScipRange(3, 9, 3, 4), enclosing = false),
        RejectedRange(1, "local 3", ScipRange(3, 9, 3, 4), enclosing = false),
        RejectedRange(2, cons, ScipRange(5, 2, 4, 7), enclosing = false),
        RejectedRange(3, cons, ScipRange(0, 4, 0, 1), enclosing = false)
      ),
      document.rejected
    )
  }

  pureTest("a negative position drops its occurrence too") {
    val document = read(metadata, documentOf("Foo.java", packedRange(Seq(-1, 0, 3))))
    expect(document.occurrences.isEmpty) and
      expect.same(Vector(ScipRange(-1, 0, -1, 3)), document.rejected.map(_.range))
  }

  pureTest("an impossible enclosing range is dropped, and its occurrence kept") {
    val occurrence = withPackedEnclosingRange(packedRange(Seq(4, 2, 9)), Seq(12, 0, 4, 1))
    val document   = read(metadata, documentOf("Foo.java", occurrence))
    expect.same(
      Vector(ScipOccurrence(ScipRange(4, 2, 4, 9), "upstream/Foo#", 0, None)),
      document.occurrences
    ) and expect.same(
      Vector(RejectedRange(0, "upstream/Foo#", ScipRange(12, 0, 4, 1), enclosing = true)),
      document.rejected
    )
  }

  pureTest("a well-formed document rejects nothing") {
    expect(read(metadata, documentOf("Foo.java", packedRange(Seq(4, 2, 9)))).rejected.isEmpty)
  }

  pureTest("a document with no relative_path is refused") {
    expect.same(
      ScipIndexError.DocumentWithoutPath,
      readError(metadata, documentOf("", packedRange(Seq(0, 0, 1))))
    )
  }

  pureTest("the documents before a failure still come out, and name the one that failed") {
    // The failing document is the third, and the error must not be reported as if the
    // first one were broken.
    val drained = drain(
      metadata,
      documentOf("A.java", packedRange(Seq(0, 0, 1))),
      documentOf("B.java", packedRange(Seq(1, 0, 1))),
      documentOf("C.java", wire.Occurrence.newBuilder.setSymbol("local 0").build)
    )
    expect.same(Vector("A.java", "B.java"), drained.paths) and
      expect.same(
        Some(
          "C.java: occurrence 0 of `local 0` has no readable range (no typed range and no packed range)"
        ),
        drained.error.map(_.message)
      )
  }

  pureTest("a failure ends the stream rather than being skipped over") {
    // After a parse error the decoder sits somewhere inside a message, and bytes from
    // there can still decode into something — so a reader that carried on past the error
    // would hand out plausible garbage. B.java is well-formed and must still not appear.
    val drained = drain(
      metadata,
      documentOf("A.java", wire.Occurrence.newBuilder.setSymbol("local 0").build),
      documentOf("B.java", packedRange(Seq(1, 0, 1)))
    )
    expect.same(Vector.empty, drained.paths) and expect(drained.error.isDefined)
  }

  pureTest("a second Metadata message means two indexes were concatenated") {
    val drained = drain(metadata, documentOf("A.java", packedRange(Seq(0, 0, 1))), metadata)
    expect.same(Vector("A.java"), drained.paths) and
      expect.same(Some(ScipIndexError.MultipleMetadata), drained.error)
  }

  test("an index with no messages at all is named as such") {
    ScipIndexReader
      .open(ByteArrayInputStream(Array.empty))
      .attempt
      .map(opened => expect.same(Left(ScipIndexException(ScipIndexError.EmptyIndex)), opened))
  }

  pureTest("a metadata-only index is valid and simply has no documents") {
    // `scip-java aggregate --allow-empty-index` produces exactly this.
    expect.same(Drained(Vector.empty, None), drain(metadata))
  }

  test("external_symbols are counted rather than parsed (notes §2)") {
    val populated = wire.Index.newBuilder
      .addExternalSymbols(
        wire.SymbolInformation.newBuilder.setSymbol("scip-java maven jdk 21 java/lang/String#")
      )
      .build
    ScipIndexReader
      .open(streamOf(metadata, populated, documentOf("A.java", packedRange(Seq(0, 0, 1)))))
      .flatMap { source =>
        for {
          documents <- source.documents.compile.toVector
          external  <- source.externalSymbolCount
        } yield expect.all(documents.map(_.relativePath) == Vector("A.java"), external == 1)
      }
  }

  pureTest("an unknown top-level field is skipped, not refused") {
    // The schema is versioned by someone else. Refusing an index because it grew a field
    // we have no use for would take a working repository's navigation away over nothing.
    val future = wire.Index.newBuilder
      .setUnknownFields(
        UnknownFieldSet.newBuilder
          .addField(99, UnknownFieldSet.Field.newBuilder.addVarint(7).build)
          .build
      )
      .build
    expect.same(
      Vector("A.java"),
      drain(metadata, future, documentOf("A.java", packedRange(Seq(0, 0, 1)))).paths
    )
  }

  pureTest("garbage in the middle of the stream is a parse failure, not a short read") {
    val bytes = ByteArrayOutputStream()
    metadata.writeTo(bytes)
    documentOf("A.java", packedRange(Seq(0, 0, 1))).writeTo(bytes)
    bytes.write(Array[Byte](0x12, 0x7f, 0x01)) // field 2, length 127, one byte of payload
    val drained = drainStream(ByteArrayInputStream(bytes.toByteArray))
    expect.same(Vector("A.java"), drained.paths) and
      expect(drained.error.exists(_.isInstanceOf[ScipIndexError.Malformed]))
  }

  pureTest("proto3's absent-or-empty strings become None") {
    // Every field read this way is nullable in Postgres (spec §3), and an empty display
    // name is not a display name.
    val occurrence = packedRange(Seq(0, 0, 1))
    val document   = wire.Index.newBuilder
      .addDocuments(
        wire.Document.newBuilder
          .setRelativePath("A.java")
          .addOccurrences(occurrence)
          .addSymbols(
            wire.SymbolInformation.newBuilder
              .setSymbol("scip-java maven . . A#")
              .setKind(wire.SymbolInformation.Kind.Class)
          )
      )
      .build
    val read   = this.read(metadata, document)
    val symbol = read.symbols.head
    expect.same(None, read.language) and
      expect.same(None, read.text) and
      expect.same(None, symbol.displayName) and
      expect.same(None, symbol.signature) and
      expect.same(None, symbol.enclosingSymbol) and
      expect.same(Vector.empty, symbol.documentation)
  }

  pureTest("an unrecognised kind number survives ingest (notes §14)") {
    // The enum has ~105 sparse, aliased values and a newer indexer will add more. Mapping
    // through the generated enum would collapse an unknown number to UNRECOGNIZED and
    // lose it; spec §3 stores the number for exactly this reason.
    val document = wire.Index.newBuilder
      .addDocuments(
        wire.Document.newBuilder
          .setRelativePath("A.java")
          .addOccurrences(packedRange(Seq(0, 0, 1)))
          .addSymbols(
            wire.SymbolInformation.newBuilder
              .setSymbol("scip-java maven . . A#")
              .setKindValue(31337)
          )
      )
      .build
    expect.same(31337, read(metadata, document).symbols.head.kindNum)
  }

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

  private def singleLine(symbol: String, line: Int, start: Int, end: Int): wire.Occurrence =
    wire.Occurrence.newBuilder
      .setSymbol(symbol)
      .setSingleLineRange(
        wire.SingleLineRange.newBuilder.setLine(line).setStartCharacter(start).setEndCharacter(end)
      )
      .build

  private def documentOf(path: String, occurrences: wire.Occurrence*): wire.Index =
    wire.Index.newBuilder
      .addDocuments(
        wire.Document.newBuilder.setRelativePath(path).addAllOccurrences(occurrences.asJava)
      )
      .build

  /** Concatenated, independently serialized `Index` messages — the aggregator's own
    * output shape (notes §1, `ScipWriter.emitTyped`).
    */
  private def streamOf(indexes: wire.Index*): InputStream = {
    val bytes = ByteArrayOutputStream()
    indexes.foreach(_.writeTo(bytes))
    ByteArrayInputStream(bytes.toByteArray)
  }

  /** Everything a drained stream can tell these tests: the documents that made it out,
    * and the error that ended it, if one did.
    *
    * Synchronous, like the fixtures: these suites are about what the reader makes of
    * particular bytes, and threading `IO` through assertions about bytes would say
    * nothing about the reader. The streaming behaviour itself is asserted as an effect in
    * `ScipIndexReaderSuite`.
    */
  private def drain(indexes: wire.Index*): Drained = drainStream(streamOf(indexes*))

  private def drainStream(source: InputStream): Drained = {
    import cats.effect.unsafe.implicits.global
    ScipIndexReader
      .open(source)
      .flatMap(_.documents.attempt.compile.toVector)
      .map { results =>
        Drained(
          documents = results.flatMap(_.toOption),
          error = results.lastOption.flatMap(_.left.toOption).map(asError)
        )
      }
      .handleError(failure => Drained(Vector.empty, Some(asError(failure))))
      .unsafeRunSync()
  }

  private def asError(failure: Throwable): ScipIndexError =
    failure match {
      case ScipIndexException(error) => error
      case other                     => unexpected(s"not a reader error: $other")
    }

  private def read(indexes: wire.Index*): ScipDocument =
    drain(indexes*).documents.headOption.getOrElse(unexpected("no document in the stream"))

  private def readError(indexes: wire.Index*): ScipIndexError =
    drain(indexes*).error.getOrElse(unexpected("expected a failure, got a clean stream"))

  private final case class Drained(
      documents: Vector[ScipDocument],
      error: Option[ScipIndexError]
  ) {
    def paths: Vector[String] = documents.map(_.relativePath)
  }
}
