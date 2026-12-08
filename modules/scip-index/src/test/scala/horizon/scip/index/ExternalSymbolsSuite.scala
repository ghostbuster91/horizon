package horizon.scip.index

import java.io.ByteArrayInputStream

import scala.jdk.CollectionConverters.*

import org.scip_code.scip as wire
import weaver.SimpleIOSuite

/** The reader keeps the relationships of `Index.external_symbols` (ADR 0045), and nothing
  * else of them. The fixture is scip-go's real index of a module whose interface the
  * standard library's `bytes.Buffer` implements: an edge only the module's own index can
  * carry, since the standard library's never names the interface.
  */
object ExternalSymbolsSuite extends SimpleIOSuite {

  private val Buffer         = "scip-go gomod github.com/golang/go/src go1.22 bytes/Buffer#"
  private val Writer         = "scip-go gomod example.com/writers v0.1.0 `example.com/writers`/Writer#"
  private val writers        = Fixtures.readAll(Fixtures.GoWriters)
  private val whole          = wire.Index.parseFrom(Fixtures.bytes(Fixtures.GoWriters))
  private val implementation =
    Relationship(
      Writer,
      isReference = false,
      isImplementation = true,
      isTypeDefinition = false,
      isDefinition = false
    )

  pureTest("scip-go's external symbol is kept with its relationship to the local interface") {
    expect.same(1, whole.getExternalSymbolsCount) and
      expect.same(
        ExternalSymbols(Vector(ExternalSymbol(Buffer, Vector(implementation))), 1, 0, 1),
        writers.externalSymbols
      )
  }

  pureTest("what the reader keeps is what a whole-message parse sees") {
    val expected = whole.getExternalSymbolsList.asScala.toVector.map { info =>
      info.getSymbol -> info.getRelationshipsList.asScala.toVector.map(r =>
        (r.getSymbol, r.getIsImplementation)
      )
    }
    val kept = writers.externalSymbols.kept.map(e =>
      e.symbol -> e.relationships.map(r => (r.symbol, r.isImplementation))
    )
    expect.same(expected, kept)
  }

  pureTest("the method-level edge scip-go computes is not in the index") {
    // scip-go links `Buffer.Write` to `Writer.Write` too, but emits only the type's entry
    // (notes §17), so there is nothing for `bytes/Buffer#Write().` to keep.
    expect(writers.externalSymbols.kept.forall(!_.symbol.contains("Write")))
  }

  test("external symbols are kept wherever they come among the documents") {
    // Both indexers write them last, but nothing in SCIP says so.
    val metadata = wire.Index.newBuilder
      .setMetadata(
        wire.Metadata.newBuilder
          .setProjectRoot("file:///build/repo")
          .setToolInfo(wire.ToolInfo.newBuilder.setName("test-indexer").setVersion("1"))
      )
      .build
    val external = wire.Index.newBuilder.addAllExternalSymbols(whole.getExternalSymbolsList).build
    val document =
      wire.Index.newBuilder.addDocuments(wire.Document.newBuilder.setRelativePath("a.go")).build
    val bytes =
      metadata.toByteArray ++ external.toByteArray ++ document.toByteArray ++ external.toByteArray
    ScipIndexReader.readAll(ByteArrayInputStream(bytes)).map { index =>
      expect.same(1, index.documents.size) and
        expect.same(2, index.externalSymbols.seen) and
        expect.same(Vector.fill(2)(Buffer), index.externalSymbols.kept.map(_.symbol))
    }
  }

  test("external symbols are complete only once the documents have been read") {
    ScipIndexReader.open(ByteArrayInputStream(Fixtures.bytes(Fixtures.GoWriters))).flatMap { source =>
      for {
        before <- source.externalSymbols
        _      <- source.documents.compile.drain
        after  <- source.externalSymbols
      } yield expect.same(0, before.seen) and expect.same(1, after.seen)
    }
  }

  test("an external symbol that is not a length-delimited message is corruption") {
    val metadata = wire.Index.newBuilder
      .setMetadata(
        wire.Metadata.newBuilder
          .setProjectRoot("file:///build/repo")
          .setToolInfo(wire.ToolInfo.newBuilder.setName("test-indexer").setVersion("1"))
      )
      .build
      .toByteArray
    // Field 3 with wire type 0 (a varint), then the varint.
    val bytes = metadata ++ Array[Byte](((3 << 3) | 0).toByte, 1)
    ScipIndexReader.readAll(ByteArrayInputStream(bytes)).attempt.map {
      case Left(ScipIndexException(ScipIndexError.Malformed(_))) => success
      case other                                                 => failure(s"expected Malformed, got $other")
    }
  }

  // --- the bound on what is held -----------------------------------------------------

  private def entry(symbol: String, relationships: Int): ExternalSymbol =
    ExternalSymbol(symbol, Vector.fill(relationships)(implementation))

  pureTest("an entry without relationships is counted, not kept") {
    expect.same(ExternalSymbols(Vector.empty, 1, 0, 0), ExternalSymbols.empty.add(entry(Buffer, 0)))
  }

  pureTest("entries past the bound are counted as dropped, and smaller ones still fit") {
    val half   = ExternalSymbols.MaxRelationships / 2
    val result = List(entry("a", half), entry("b", half), entry("c", 1), entry("d", 0))
      .foldLeft(ExternalSymbols.empty)(_.add(_))
    expect.same(Vector("a", "b"), result.kept.map(_.symbol)) and
      expect.same(4, result.seen) and
      expect.same(1, result.dropped) and
      expect.same(ExternalSymbols.MaxRelationships, result.relationshipCount)
  }

}
