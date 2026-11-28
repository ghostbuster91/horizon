package horizon.scip.index
import java.io.ByteArrayInputStream

import scala.annotation.nowarn
import scala.jdk.CollectionConverters.*

import com.google.protobuf.{CodedInputStream, WireFormat}
import org.scip_code.scip as wire
import weaver.{Expectations, SimpleIOSuite}

/** Spec §8, item 4: confirm the stream layout by parsing a real `index.scip`
  * incrementally and checking it against a whole-message parse.
  *
  * This is the one test allowed to call `Index.parseFrom` on a whole file — it is the
  * oracle, and the reason the reader exists is that ingest must not do this. The two
  * parses agreeing is what makes "a stream of concatenated `Index` messages" (notes §1) a
  * verified property of our indexer's output rather than a reading of its source.
  */
object StreamLayoutSuite extends SimpleIOSuite {

  private val bytes = Fixtures.bytes("java-common.index.scip")

  private val whole: wire.Index = wire.Index.parseFrom(bytes)

  private val streamed: ScipIndex =
    ScipIndexReader.readAll(ByteArrayInputStream(bytes)) match {
      case Right(index) => index
      case Left(error)  => unexpected(s"streaming parse failed: ${error.message}")
    }

  pureTest("the file is one metadata message followed by one message per document") {
    // Protobuf's repeated-field merge semantics hide this: the concatenation parses as a
    // single Index either way. Walking the top-level tags is the only way to see it.
    val in     = CodedInputStream.newInstance(bytes)
    val fields = Iterator
      .continually(in.readTag())
      .takeWhile(_ != 0)
      .map { tag =>
        val field = WireFormat.getTagFieldNumber(tag)
        in.skipField(tag)
        field
      }
      .toVector

    expect.same(1, fields.head)
    expect.same(1, fields.count(_ == 1))
    expect.same(26, fields.count(_ == 2))
    expect.same(Vector(1, 2), fields.distinct.sorted)
  }

  pureTest("the streamed parse sees exactly what a whole-message parse sees") {
    expect.same(whole.getDocumentsCount, streamed.documents.size)
    expect.same(whole.getMetadata.getProjectRoot, streamed.metadata.projectRoot)
    expect.same(whole.getMetadata.getToolInfo.getName, streamed.metadata.tool.name)
    expect.same(whole.getMetadata.getToolInfo.getVersion, streamed.metadata.tool.version)
    expect.same(whole.getExternalSymbolsCount, streamed.externalSymbolCount)

    val expected = whole.getDocumentsList.asScala.toVector
      .map(d => (d.getRelativePath, d.getOccurrencesCount, d.getSymbolsCount))
      .sorted
    val actual = streamed.documents
      .map(d => (d.relativePath, d.occurrences.size, d.symbols.size))
      .sorted
    expect.same(expected, actual)
  }

  pureTest("every occurrence of every document maps to the same range and symbol") {
    // Guards the fork's two typed `oneof`s against being read as each other (notes §6),
    // over all 848 occurrences rather than the handful pinned by name elsewhere.
    val byPath = streamed.documents.map(document => document.relativePath -> document).toMap
    forEach(whole.getDocumentsList.asScala.toList) { expected =>
      val actual = byPath.getOrElse(expected.getRelativePath, unexpected("missing document"))
      forEach(expected.getOccurrencesList.asScala.toList.zip(actual.occurrences)) {
        (wireOccurrence, mapped) =>
          val range =
            if wireOccurrence.hasSingleLineRange then {
              val single = wireOccurrence.getSingleLineRange
              ScipRange(
                single.getLine,
                single.getStartCharacter,
                single.getLine,
                single.getEndCharacter
              )
            } else {
              val multi = wireOccurrence.getMultiLineRange
              ScipRange(
                multi.getStartLine,
                multi.getStartCharacter,
                multi.getEndLine,
                multi.getEndCharacter
              )
            }
          expect.all(
            wireOccurrence.getSymbol == mapped.symbol,
            wireOccurrence.getSymbolRoles == mapped.symbolRoles,
            range == mapped.range
          )
      }
    }
  }

  pureTest("no occurrence uses the packed range field (notes §6)") {
    // Our fork never writes it and its own reader throws on an untyped occurrence. The
    // reader accepts the packed form anyway, for upstream indexers — but if this ever
    // starts failing, scip-java changed encoding and notes §6 is stale.
    expect.same(0, packedRangeCount)
  }

  /** The fork marks both packed fields `[deprecated = true]`; counting them is the point. */
  @nowarn("msg=deprecated")
  private def packedRangeCount: Int =
    whole.getDocumentsList.asScala
      .flatMap(_.getOccurrencesList.asScala)
      .count(o => o.getRangeCount > 0 || o.getEnclosingRangeCount > 0)

  pureTest("a per-file shard is refused, not ingested (notes §15)") {
    // A shard is an Index with one Document and no Metadata. Without project_root its
    // paths cannot be made repo-relative, and its symbols are bare unqualified
    // descriptors — so ingesting one would produce a snapshot whose symbols join against
    // nothing and whose paths point nowhere.
    val shard = Fixtures.bytes("Methods.java.shard.scip")
    expect.same(false, wire.Index.parseFrom(shard).hasMetadata)
    expect.same(1, wire.Index.parseFrom(shard).getDocumentsCount)
    expect.same(
      Some(ScipIndexError.NotAnAggregatedIndex),
      ScipIndexReader.open(ByteArrayInputStream(shard)).left.toOption
    )
  }

  pureTest("a shard's symbols are unqualified, which is why refusing it is the right call") {
    val shard   = wire.Index.parseFrom(Fixtures.bytes("Methods.java.shard.scip"))
    val symbols = shard.getDocuments(0).getOccurrencesList.asScala.map(_.getSymbol).distinct
    expect(symbols.exists(_ == "minimized/Methods#"))
    expect(!symbols.exists(_.startsWith("scip-java ")))
  }
}
