package horizon.scip.index

import com.google.protobuf.{CodedInputStream, WireFormat}
import org.scip_code.scip as wire

import java.io.ByteArrayInputStream
import scala.annotation.nowarn
import scala.jdk.CollectionConverters.*

/** Spec §8, item 4: confirm the stream layout by parsing a real `index.scip`
  * incrementally and checking it against a whole-message parse.
  *
  * This is the one test allowed to call `Index.parseFrom` on a whole file — it is the
  * oracle, and the reason the reader exists is that ingest must not do this. The two
  * parses agreeing is what makes "a stream of concatenated `Index` messages" (notes §1) a
  * verified property of our indexer's output rather than a reading of its source.
  */
class StreamLayoutTest extends munit.FunSuite:

  private val bytes = Fixtures.bytes("java-common.index.scip")

  private val whole: wire.Index = wire.Index.parseFrom(bytes)

  private val streamed: ScipIndex =
    ScipIndexReader.readAll(ByteArrayInputStream(bytes)) match
      case Right(index) => index
      case Left(error)  => fail(s"streaming parse failed: ${error.message}")

  test("the file is one metadata message followed by one message per document"):
    // Protobuf's repeated-field merge semantics hide this: the concatenation parses as a
    // single Index either way. Walking the top-level tags is the only way to see it.
    val in = CodedInputStream.newInstance(bytes)
    val fields = Iterator
      .continually(in.readTag())
      .takeWhile(_ != 0)
      .map: tag =>
        val field = WireFormat.getTagFieldNumber(tag)
        in.skipField(tag)
        field
      .toVector

    assertEquals(fields.head, 1, "the stream does not begin with Metadata")
    assertEquals(fields.count(_ == 1), 1, "more than one Metadata message")
    assertEquals(fields.count(_ == 2), 26, "unexpected number of document messages")
    assertEquals(fields.distinct.sorted, Vector(1, 2))

  test("the streamed parse sees exactly what a whole-message parse sees"):
    assertEquals(streamed.documents.size, whole.getDocumentsCount)
    assertEquals(streamed.metadata.projectRoot, whole.getMetadata.getProjectRoot)
    assertEquals(streamed.metadata.tool.name, whole.getMetadata.getToolInfo.getName)
    assertEquals(streamed.metadata.tool.version, whole.getMetadata.getToolInfo.getVersion)
    assertEquals(streamed.externalSymbolCount, whole.getExternalSymbolsCount)

    val expected = whole.getDocumentsList.asScala.toVector
      .map(d => (d.getRelativePath, d.getOccurrencesCount, d.getSymbolsCount))
      .sorted
    val actual = streamed.documents
      .map(d => (d.relativePath, d.occurrences.size, d.symbols.size))
      .sorted
    assertEquals(actual, expected)

  test("every occurrence of every document maps to the same range and symbol"):
    // Guards the fork's two typed `oneof`s against being read as each other (notes §6),
    // over all 848 occurrences rather than the handful pinned by name elsewhere.
    val byPath = streamed.documents.map(d => d.relativePath -> d).toMap
    whole.getDocumentsList.asScala.foreach: expected =>
      val actual = byPath.getOrElse(expected.getRelativePath, fail("missing document"))
      expected.getOccurrencesList.asScala.zip(actual.occurrences).foreach: (wireOccurrence, mapped) =>
        assertEquals(mapped.symbol, wireOccurrence.getSymbol)
        assertEquals(mapped.symbolRoles, wireOccurrence.getSymbolRoles)
        val range =
          if wireOccurrence.hasSingleLineRange then
            val r = wireOccurrence.getSingleLineRange
            ScipRange(r.getLine, r.getStartCharacter, r.getLine, r.getEndCharacter)
          else
            val r = wireOccurrence.getMultiLineRange
            ScipRange(r.getStartLine, r.getStartCharacter, r.getEndLine, r.getEndCharacter)
        assertEquals(mapped.range, range)

  test("no occurrence uses the packed range field (notes §6)"):
    // Our fork never writes it and its own reader throws on an untyped occurrence. The
    // reader accepts the packed form anyway, for upstream indexers — but if this ever
    // starts failing, scip-java changed encoding and notes §6 is stale.
    assertEquals(packedRangeCount, 0)

  /** The fork marks both packed fields `[deprecated = true]`; counting them is the point. */
  @nowarn("msg=deprecated")
  private def packedRangeCount: Int =
    whole.getDocumentsList.asScala
      .flatMap(_.getOccurrencesList.asScala)
      .count(o => o.getRangeCount > 0 || o.getEnclosingRangeCount > 0)

  test("a per-file shard is refused, not ingested (notes §15)"):
    // A shard is an Index with one Document and no Metadata. Without project_root its
    // paths cannot be made repo-relative, and its symbols are bare unqualified
    // descriptors — so ingesting one would produce a snapshot whose symbols join against
    // nothing and whose paths point nowhere.
    val shard = Fixtures.bytes("Methods.java.shard.scip")
    assertEquals(wire.Index.parseFrom(shard).hasMetadata, false)
    assertEquals(wire.Index.parseFrom(shard).getDocumentsCount, 1)
    assertEquals(
      ScipIndexReader.open(ByteArrayInputStream(shard)).left.toOption,
      Some(ScipIndexError.NotAnAggregatedIndex)
    )

  test("a shard's symbols are unqualified, which is why refusing it is the right call"):
    val shard = wire.Index.parseFrom(Fixtures.bytes("Methods.java.shard.scip"))
    val symbols = shard.getDocuments(0).getOccurrencesList.asScala.map(_.getSymbol).distinct
    assert(
      symbols.exists(_ == "minimized/Methods#"),
      s"expected bare descriptors in a shard, got: ${symbols.take(3)}"
    )
    assert(
      !symbols.exists(_.startsWith("scip-java ")),
      "shard symbols are qualified — notes §15 is stale"
    )
