package horizon.scip.index

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}

import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Ref}
import com.google.protobuf.{CodedInputStream, CodedOutputStream, UnknownFieldSet, WireFormat}
import fs2.Stream
import org.scip_code.scip as wire
import weaver.SimpleIOSuite

/** ADR 0014: `horizon upload` fills in `Document.text` before sending the index.
  *
  * The committed fixture carries text in all 26 of its documents (see the resources
  * README), which makes it its own oracle: strip the text, fill it back from the texts the
  * fixture had, and the result must be the fixture, byte for byte.
  */
object ScipTextFillSuite extends SimpleIOSuite {

  private val fixture: Array[Byte] = Fixtures.bytes("java-common.index.scip")

  private val fixtureTexts: Map[String, String] =
    wire.Index
      .parseFrom(fixture)
      .getDocumentsList
      .asScala
      .map(d => d.getRelativePath -> d.getText)
      .toMap

  test("an index that already has every text comes out byte-identical") {
    fill(fixture, _ => SourceLookup.Missing).map { (out, summary) =>
      expect(out.sameElements(fixture)) and
        expect.same(FillSummary(0, 26, Vector.empty, Vector.empty, 0, Vector.empty), summary)
    }
  }

  test("stripping the text and filling it back reproduces the fixture exactly") {
    val stripped = stripText(fixture)
    fill(stripped, path => fixtureTexts.get(path).fold(SourceLookup.Missing)(SourceLookup.Found(_)))
      .map { (out, summary) =>
        expect(!stripped.sameElements(fixture)) and
          expect(out.sameElements(fixture)) and
          expect.same(FillSummary(26, 0, Vector.empty, Vector.empty, 0, Vector.empty), summary)
      }
  }

  test("missing and refused files are reported and left without text") {
    val refused = pathEndingIn("minimized/Methods.java")
    val missing = pathEndingIn("minimized/Docstrings.java")
    fill(
      stripText(fixture),
      {
        case `refused` => SourceLookup.Refused("outside the source root")
        case `missing` => SourceLookup.Missing
        case path      => SourceLookup.Found(fixtureTexts(path))
      }
    ).map { (out, summary) =>
      val texts = documents(out).map(d => d.getRelativePath -> d.getText).toMap
      expect.same(24, summary.filled) and
        expect.same(Vector(missing), summary.missing) and
        expect.same(Vector(refused -> "outside the source root"), summary.refused) and
        expect.same(26, summary.documents) and
        expect.same("", texts(refused)) and
        expect.same("", texts(missing)) and
        expect(fixtureTexts(missing).nonEmpty)
    }
  }

  test("the filled index still reads, with the text where it was filled") {
    for {
      filled <- fill(stripText(fixture), path => SourceLookup.Found(fixtureTexts(path)))
      read   <- ScipIndexReader.readAll(ByteArrayInputStream(filled._1))
    } yield expect.same(26, read.documents.count(_.text.isDefined)) and
      expect.same(
        fixtureTexts,
        read.documents.map(d => d.relativePath -> d.text.getOrElse("")).toMap
      )
  }

  test("an upstream single-message index works, and external symbols survive") {
    val external =
      wire.SymbolInformation.newBuilder.setSymbol("rust-analyzer cargo std 1.0 Vec#").build
    val index = wire.Index.newBuilder
      .setMetadata(metadataOf("file:///work/repo/"))
      .addDocuments(documentOf("src/lib.rs", text = ""))
      .addDocuments(documentOf("src/main.rs", text = "fn main() {}\n"))
      .addExternalSymbols(external)
      .build
    fill(index.toByteArray, path => SourceLookup.Found(s"// $path\n")).map { (out, summary) =>
      val parsed = wire.Index.parseFrom(out)
      expect.same(FillSummary(1, 1, Vector.empty, Vector.empty, 0, Vector.empty), summary) and
        expect.same(
          List("src/lib.rs" -> "// src/lib.rs\n", "src/main.rs" -> "fn main() {}\n"),
          parsed.getDocumentsList.asScala.toList.map(d => d.getRelativePath -> d.getText)
        ) and
        expect.same(List(external), parsed.getExternalSymbolsList.asScala.toList) and
        expect.same(index.getMetadata, parsed.getMetadata)
    }
  }

  test("a top-level field this schema does not know is copied, not dropped") {
    // An index from a newer SCIP than our bindings: the fill must not be the thing that
    // loses its extra field before it ever reaches the server.
    def withUnknown(document: wire.Document): Array[Byte] =
      concat(
        frame(Frames.MetadataField, metadataOf("file:///repo/").toByteArray),
        unknownVarint(99, 7L),
        frame(Frames.DocumentsField, document.toByteArray)
      )
    val input    = withUnknown(documentOf("A.java", text = ""))
    val expected = withUnknown(documentOf("A.java", text = "class A {}\n"))
    fill(input, _ => SourceLookup.Found("class A {}\n")).map { (out, _) =>
      expect(out.sameElements(expected))
    }
  }

  test("files the index does not name are appended as documents with text only") {
    val indexed = fixtureTexts.keySet
    Ref.of[IO, Option[Set[String]]](None).flatMap { seen =>
      val sources = new SourceTexts[IO] {
        override def read(relativePath: String): IO[SourceLookup] =
          IO.pure(SourceLookup.Missing)
        override def unindexed(named: Set[String]): Stream[IO, UnindexedFile] =
          Stream.exec(seen.set(Some(named))) ++ Stream(
            UnindexedFile.Text("README.md", "# readme\n"),
            UnindexedFile.Skipped("logo.png", "binary"),
            UnindexedFile.Text("build.sbt", "lazy val root = project\n")
          )
        override def untracked(named: Set[String]): IO[Option[Set[String]]] = IO.none
      }
      val out = ByteArrayOutputStream()
      for {
        summary <- ScipTextFill.fill(ByteArrayInputStream(fixture), out)(_ => IO.pure(sources))
        named   <- seen.get
        read    <- ScipIndexReader.readAll(ByteArrayInputStream(out.toByteArray))
      } yield {
        val byPath = read.documents.map(d => d.relativePath -> d).toMap
        // The indexer's bytes come first, untouched; the appended documents follow.
        expect(out.toByteArray.take(fixture.length).sameElements(fixture)) and
          expect.same(Some(indexed), named) and
          expect.same(28, read.documents.size) and
          expect.same(26, summary.documents) and
          expect.same(2, summary.unindexed) and
          expect.same(Vector("logo.png" -> "binary"), summary.skipped) and
          expect.same(Some("# readme\n"), byPath("README.md").text) and
          expect(byPath("README.md").occurrences.isEmpty) and
          expect(byPath("README.md").symbols.isEmpty) and
          expect.same(None, byPath("README.md").language) and
          expect(!byPath.contains("logo.png"))
      }
    }
  }

  test("the indexed files git does not track are reported, sorted, and only when known") {
    val generated                                             = fixtureTexts.keys.toVector.sorted.take(2)
    def sources(answer: Option[Set[String]]): SourceTexts[IO] =
      new SourceTexts[IO] {
        override def read(relativePath: String): IO[SourceLookup]             = IO.pure(SourceLookup.Missing)
        override def unindexed(named: Set[String]): Stream[IO, UnindexedFile] = Stream.empty
        override def untracked(named: Set[String]): IO[Option[Set[String]]]   =
          IO.pure(answer.map(_.intersect(named)))
      }
    def untrackedOf(answer: Option[Set[String]]): IO[Option[Vector[String]]] =
      ScipTextFill
        .fill(ByteArrayInputStream(fixture), ByteArrayOutputStream())(_ => IO.pure(sources(answer)))
        .map(_.untracked)
    for {
      known   <- untrackedOf(Some(generated.reverse.toSet))
      none    <- untrackedOf(Some(Set.empty))
      unknown <- untrackedOf(None)
    } yield expect.same(Some(generated), known) and
      expect.same(Some(Vector.empty[String]), none) and
      expect.same(None, unknown)
  }

  test("the sources are built from the index's own metadata") {
    Ref.of[IO, Option[String]](None).flatMap { seen =>
      val input =
        concat(frame(Frames.MetadataField, metadataOf("file:///ci/checkout/").toByteArray))
      ScipTextFill
        .fill(ByteArrayInputStream(input), ByteArrayOutputStream()) { metadata =>
          seen.set(Some(metadata.projectRoot)).as(lookup(_ => SourceLookup.Missing))
        }
        .flatMap(_ => seen.get)
        .map(root => expect.same(Some("file:///ci/checkout/"), root))
    }
  }

  test("a document before any metadata is a shard, not an index") {
    errorOf(frame(Frames.DocumentsField, documentOf("A.java", "").toByteArray))
      .map(error => expect.same(Some(ScipIndexError.NotAnAggregatedIndex), error))
  }

  test("an empty stream is an empty index") {
    errorOf(Array.emptyByteArray).map(error => expect.same(Some(ScipIndexError.EmptyIndex), error))
  }

  test("a second metadata message is refused") {
    val meta = frame(Frames.MetadataField, metadataOf("file:///repo/").toByteArray)
    errorOf(concat(meta, meta)).map(error =>
      expect.same(Some(ScipIndexError.MultipleMetadata), error)
    )
  }

  test("a document without a path is refused") {
    errorOf(
      concat(
        frame(Frames.MetadataField, metadataOf("file:///repo/").toByteArray),
        frame(Frames.DocumentsField, documentOf("", "").toByteArray)
      )
    ).map(error => expect.same(Some(ScipIndexError.DocumentWithoutPath), error))
  }

  test("a truncated index is malformed") {
    errorOf(fixture.take(fixture.length / 2)).map {
      case Some(ScipIndexError.Malformed(_)) => success
      case other                             => failure(s"expected Malformed, got $other")
    }
  }

  test("metadata without a project root is refused before any source is read") {
    errorOf(frame(Frames.MetadataField, wire.Metadata.newBuilder.build.toByteArray))
      .map(error => expect.same(Some(ScipIndexError.EmptyMetadata("project_root")), error))
  }

  test("a single top-level frame exceeding maxFrameBytes is rejected as Malformed") {
    val out = ByteArrayOutputStream()
    ScipTextFill
      .fill(ByteArrayInputStream(fixture), out, maxFrameBytes = 1024)(_ =>
        IO.pure(lookup(_ => SourceLookup.Missing))
      )
      .attempt
      .map {
        case Left(ScipIndexException(ScipIndexError.Malformed(_))) => success
        case other                                                 => failure(s"expected Malformed, got $other")
      }
  }

  private def pathEndingIn(suffix: String): String =
    fixtureTexts.keys
      .find(_.endsWith(suffix))
      .getOrElse(unexpected(s"no document ending in $suffix"))

  private def fill(
      input: Array[Byte],
      find: String => SourceLookup
  ): IO[(Array[Byte], FillSummary)] = {
    val out = ByteArrayOutputStream()
    ScipTextFill
      .fill(ByteArrayInputStream(input), out)(_ => IO.pure(lookup(find)))
      .map(summary => (out.toByteArray, summary))
  }

  private def errorOf(input: Array[Byte]): IO[Option[ScipIndexError]] =
    fill(input, _ => SourceLookup.Missing).attempt.map {
      case Left(ScipIndexException(error)) => Some(error)
      case _                               => None
    }

  private def lookup(find: String => SourceLookup): SourceTexts[IO] =
    new SourceTexts[IO] {
      override def read(relativePath: String): IO[SourceLookup]             = IO.pure(find(relativePath))
      override def unindexed(named: Set[String]): Stream[IO, UnindexedFile] = Stream.empty
      override def untracked(named: Set[String]): IO[Option[Set[String]]]   = IO.none
    }

  private def metadataOf(projectRoot: String): wire.Metadata =
    wire.Metadata.newBuilder
      .setProjectRoot(projectRoot)
      .setToolInfo(wire.ToolInfo.newBuilder.setName("test-indexer").setVersion("1"))
      .build

  private def documentOf(path: String, text: String): wire.Document =
    wire.Document.newBuilder.setRelativePath(path).setLanguage("java").setText(text).build

  /** The fixture with every document's text cleared, in its original stream layout. */
  private def stripText(bytes: Array[Byte]): Array[Byte] = {
    val in  = CodedInputStream.newInstance(bytes)
    val buf = ByteArrayOutputStream()
    val out = CodedOutputStream.newInstance(buf)
    Iterator.continually(in.readTag()).takeWhile(_ != 0).foreach { tag =>
      if (WireFormat.getTagFieldNumber(tag) == Frames.DocumentsField) {
        val document = wire.Document.parseFrom(in.readByteArray())
        out.writeByteArray(Frames.DocumentsField, document.toBuilder.clearText().build.toByteArray)
      } else {
        val field = UnknownFieldSet.newBuilder
        val _     = field.mergeFieldFrom(tag, in)
        field.build.writeTo(out)
      }
    }
    out.flush()
    buf.toByteArray
  }

  private def documents(bytes: Array[Byte]): List[wire.Document] =
    wire.Index.parseFrom(bytes).getDocumentsList.asScala.toList

  private def frame(field: Int, bytes: Array[Byte]): Array[Byte] =
    encoded(_.writeByteArray(field, bytes))

  private def unknownVarint(field: Int, value: Long): Array[Byte] =
    encoded(_.writeUInt64(field, value))

  private def encoded(write: CodedOutputStream => Unit): Array[Byte] = {
    val buf = ByteArrayOutputStream()
    val out = CodedOutputStream.newInstance(buf)
    write(out)
    out.flush()
    buf.toByteArray
  }

  private def concat(parts: Array[Byte]*): Array[Byte] = parts.toArray.flatten
}
