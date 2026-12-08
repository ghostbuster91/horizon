package horizon.scip.index
import java.io.{ByteArrayInputStream, InputStream}

import scala.util.Using

import weaver.{Expectations, SimpleIOSuite}

/** Reads a real aggregated index — unmodified scip-java output, see
  * `src/test/resources/README.md` — and pins what it contains.
  *
  * The numbers here are deliberately exact. They are the fixture's description of the
  * wire format, so a change in any of them is a change in what the indexer emits, and
  * that is precisely the event [[docs/scip-notes.md]] exists to catch.
  */
object ScipIndexReaderSuite extends SimpleIOSuite {

  private val index: ScipIndex = Fixtures.readAll("java-common.index.scip")

  private def document(suffix: String): ScipDocument =
    index.documents
      .find(_.relativePath.endsWith(suffix))
      .getOrElse(unexpected(s"no document ending in $suffix"))

  pureTest("the metadata-only leading Index becomes the snapshot identity") {
    expect.same("scip-java", index.metadata.tool.name) and
      expect(index.metadata.tool.version.nonEmpty) and
      // Kept verbatim, as the build machine wrote it: resolving it against a repo root is
      // ingest's job (spec §4), and a reader that normalized it would hide the guess.
      expect(index.metadata.projectRoot.startsWith("file:///"))
  }

  pureTest("external_symbols is empty — Horizon is the join (notes §2)") {
    // The tripwire for the product thesis. If this ever fires, the indexer started
    // resolving cross-repo symbols itself and spec §1 needs rereading.
    expect.same(0, index.externalSymbolCount)
  }

  pureTest("every document in the stream is read") {
    expect.same(26, index.documents.size) and
      expect.same(848, index.documents.map(_.occurrences.size).sum) and
      expect.same(276, index.documents.map(_.symbols.size).sum) and
      expect.same(48, index.documents.flatMap(_.symbols).map(_.relationships.size).sum)
  }

  pureTest("documents carry a language string, not the Language enum (notes §15)") {
    expect.same(Vector("java"), index.documents.flatMap(_.language).distinct)
  }

  pureTest("only the Definition role bit is ever set (notes §5)") {
    val roles = index.documents.flatMap(_.occurrences).map(_.symbolRoles).distinct.sorted
    expect.same(Vector(0, 1), roles) and
      expect.same(276, index.documents.flatMap(_.occurrences).count(_.isDefinition))
  }

  pureTest("ranges come back as the two typed forms, mostly single-line (notes §6)") {
    val ranges = index.documents.flatMap(_.occurrences).map(_.range)
    expect.same(842, ranges.count(_.isSingleLine)) and
      expect.same(6, ranges.count(!_.isSingleLine))
  }

  pureTest("a multi-line range keeps both of its lines") {
    // Lombok's generated builder: the whole annotation spans two lines, so every symbol
    // it generates is attributed to the same multi-line range.
    val multiLine = document("minimized/LombokBuilder.java").occurrences
      .filterNot(_.range.isSingleLine)
    expect.same(6, multiLine.size) and
      expect.same(
        ScipRange(startLine = 2, startCharacter = 15, endLine = 3, endCharacter = 11),
        multiLine.head.range
      ) and
      expect.same("scip-java maven . . minimized/Hello#HelloBuilder#", multiLine.head.symbol)
  }

  pureTest("a definition occurrence carries its symbol, role and enclosing range") {
    val occurrences     = document("minimized/Methods.java").occurrences
    val classDefinition = occurrences.head
    expect.same(48, occurrences.size) and
      expect.same("scip-java maven . . minimized/Methods#", classDefinition.symbol) and
      expect.same(ScipRange(2, 13, 2, 20), classDefinition.range) and
      expect(classDefinition.isDefinition) and
      // The class body, which is what makes "jump to the definition and show its extent"
      // possible without re-parsing the source.
      expect.same(Some(ScipRange(2, 0, 27, 1)), classDefinition.enclosingRange)
  }

  pureTest("a reference into a dependency carries full coordinates and no enclosing range") {
    // The outbound half of spec §7: this repo has no maven-publish, so its own symbols
    // are sentinels — but its references out to the JDK are fully qualified, and that is
    // what makes a leaf repo navigable into its dependencies.
    val jdkReference = document("minimized/Methods.java").occurrences
      .find(_.symbol.contains("java/lang/String#"))
      .getOrElse(unexpected("no reference to java/lang/String#"))
    expect.same("scip-java maven jdk 21 java/lang/String#", jdkReference.symbol) and
      expect(!jdkReference.isDefinition) and
      expect.same(None, jdkReference.enclosingRange)
  }

  pureTest("SymbolInformation keeps the numeric kind, display name and signature (notes §14)") {
    val symbols = document("minimized/Methods.java").symbols
    val methods = symbols
      .find(_.symbol == "scip-java maven . . minimized/Methods#")
      .getOrElse(unexpected("no SymbolInformation for minimized/Methods#"))
    expect.same(18, symbols.size) and
      expect.same(7, methods.kindNum) and
      expect.same(Some("Methods"), methods.displayName) and
      expect.same(Some("public class Methods"), methods.signature) and
      expect.same(Vector.empty, methods.documentation) and
      expect.same(Vector.empty, methods.relationships)
  }

  pureTest("overloads are distinguished only by their (+N) ordinal (notes §12)") {
    // No parameter types anywhere in the symbol: the two signatures differ, the symbols
    // differ only by the ordinal. This is the renumbering hazard spec §2 answers with
    // exact resolution against immutable releases.
    val overloads = document("minimized/Methods.java").symbols
      .filter(_.displayName.contains("overload"))
      .map(s => (s.symbol, s.kindNum, s.signature))
    expect.same(
      Vector(
        (
          "scip-java maven . . minimized/Methods#overload().",
          26,
          Some("private int overload(int value)")
        ),
        (
          "scip-java maven . . minimized/Methods#overload(+1).",
          26,
          Some("private String overload(String value)")
        )
      ),
      overloads
    )
  }

  pureTest("enclosing_symbol is set for locals and for nothing else (notes §13)") {
    // Which makes it a cheap, parse-free test for "this symbol is document-scoped and
    // must not reach the global symbol table" (notes §7, spec §2).
    val misattributed = index.documents
      .flatMap(_.symbols)
      .filter(s => s.enclosingSymbol.isDefined != s.symbol.startsWith("local "))
      .map(_.symbol)
    expect.same(Vector.empty, misattributed)
  }

  pureTest("a local's enclosing symbol is the definition it belongs to") {
    val local = document("minimized/Methods.java").symbols
      .find(_.symbol == "local 0")
      .getOrElse(unexpected("no SymbolInformation for local 0"))
    expect.same(Some("value"), local.displayName) and
      expect.same(Some("int value"), local.signature) and
      expect.same(Some("scip-java maven . . minimized/Methods#overload()."), local.enclosingSymbol)
  }

  pureTest("relationships model supertypes, overrides and the synthesized inverses (notes §13)") {
    val overrides = document("minimized/Overrides.java").symbols

    val subclass = overrides
      .find(_.symbol == "scip-java maven . . minimized/Overrides#Child#")
      .getOrElse(unexpected("no SymbolInformation for Overrides#Child#"))

    // An override is is_implementation *and* is_reference, and the aggregator also writes
    // the inverse edge (parent -> child), which is what makes find-implementations work
    // without a recursive query.
    val parentMethod = overrides
      .find(_.symbol == "scip-java maven . . minimized/Overrides#stuff().")
      .getOrElse(unexpected("no SymbolInformation for Overrides#stuff()."))

    expect.same(
      Vector(
        Relationship(
          symbol = "scip-java maven . . minimized/Overrides#",
          isReference = false,
          isImplementation = true,
          isTypeDefinition = false,
          isDefinition = false
        )
      ),
      subclass.relationships
    ) and
      expect.same(
        Vector(
          Relationship(
            symbol = "scip-java maven . . minimized/Overrides#Child#stuff().",
            isReference = true,
            isImplementation = true,
            isTypeDefinition = false,
            isDefinition = false
          )
        ),
        parentMethod.relationships
      )
  }

  pureTest("documentation is read when the source had javadoc") {
    val documented = document("minimized/Docstrings.java").symbols
      .find(_.symbol == "scip-java maven . . minimized/Docstrings#")
      .getOrElse(unexpected("no SymbolInformation for Docstrings#"))
    expect.same(Vector("Example class docstring. "), documented.documentation)
  }

  pureTest("Document.text is surfaced when the index carries it (notes §4)") {
    // Ingest's source of file contents once ADR 0014 lands, so the reader must hand it
    // over intact.
    expect.same(26, index.documents.count(_.text.isDefined)) and
      expect(document("minimized/Methods.java").text.exists(_.contains("class Methods")))
  }

  test("documents are pulled one at a time, not materialized up front") {
    // The guarantee that makes a hundreds-of-megabyte index ingestible (notes §1, §10):
    // a reader that needed the whole stream could not emit a document from a prefix of it.
    // Truncating mid-stream must therefore still yield documents, and then fail loudly
    // rather than report a short index as complete.
    val bytes  = Fixtures.bytes("java-common.index.scip")
    val prefix = bytes.take(bytes.length / 2)

    ScipIndexReader
      .open(ByteArrayInputStream(prefix))
      .flatMap(_.documents.attempt.compile.toVector)
      .map { results =>
        val read  = results.count(_.isRight)
        val error = results.lastOption.flatMap(_.left.toOption)
        expect.all(
          read > 0,
          read < 26,
          error.exists {
            case ScipIndexException(ScipIndexError.Malformed(_)) => true
            case _                                               => false
          }
        )
      }
  }

  test("a single top-level frame exceeding maxFrameBytes is rejected as Malformed") {
    val bytes = Fixtures.bytes("java-common.index.scip")
    ScipIndexReader
      .open(ByteArrayInputStream(bytes), maxFrameBytes = 1024)
      .flatMap(_.documents.compile.drain)
      .attempt
      .map {
        case Left(ScipIndexException(ScipIndexError.Malformed(_))) => success
        case other                                                 => failure(s"expected Malformed, got $other")
      }
  }
}

object Fixtures {

  def bytes(name: String): Array[Byte] =
    Using.resource(stream(name))(_.readAllBytes())

  def stream(name: String): InputStream = {
    val in = getClass.getResourceAsStream(s"/$name")
    require(in != null, s"missing test resource: $name")
    in
  }

  /** Runs the reader to completion.
    *
    * `unsafeRunSync` because this is a fixture: the suites that use it compare numbers
    * derived from the index against what the code under test produced, and threading `IO`
    * through those derivations would say nothing about the thing being tested. The reader
    * itself is exercised as an effect by the suite above.
    */
  def readAll(name: String): ScipIndex = {
    import cats.effect.unsafe.implicits.global
    Using.resource(stream(name))(ScipIndexReader.readAll(_).unsafeRunSync())
  }

  /** scip-go's index of `go-unicode/main.go` (see the resources README): one Go file with
    * non-ASCII names, versioned `.` because it was indexed outside git.
    */
  val GoUnicode: String = "go-unicode.index.scip"

  /** The source `GoUnicode` indexes, read as UTF-8. */
  lazy val goUnicodeSource: String = goSource("go-unicode", "main.go")

  /** `GoUnicode` as `horizon upload` sends it: with `main.go`'s text filled in, which is
    * what the reader converts its columns by.
    */
  lazy val goUnicodeFilled: ScipIndex = filled(GoUnicode, "go-unicode")

  /** scip-go's index of `go-writers/writers.go`, versioned `v0.1.0`: a local interface
    * that the standard library's `bytes.Buffer` implements, which scip-go records as an
    * external symbol (notes §17).
    */
  val GoWriters: String = "go-writers.index.scip"

  lazy val goWritersFilled: ScipIndex = filled(GoWriters, "go-writers")

  /** A source of the module the scip-go fixture `directory` holds, read as UTF-8. */
  def goSource(directory: String, relativePath: String): String =
    new String(bytes(s"$directory/$relativePath"), java.nio.charset.StandardCharsets.UTF_8)

  /** `index` with each document's text filled in from `directory`, as `horizon upload`
    * fills it from a checkout.
    */
  def filled(index: String, directory: String): ScipIndex = {
    import cats.effect.unsafe.implicits.global
    import cats.effect.IO
    val texts = new SourceTexts[IO] {
      override def read(relativePath: String): IO[SourceLookup] =
        IO(Option(getClass.getResource(s"/$directory/$relativePath")))
          .map(
            _.fold(SourceLookup.Missing)(_ => SourceLookup.Found(goSource(directory, relativePath)))
          )
      override def unindexed(indexed: Set[String]): fs2.Stream[IO, UnindexedFile] =
        fs2.Stream.empty
      override def untracked(indexed: Set[String]): IO[Option[Set[String]]] = IO.none
    }
    val out = java.io.ByteArrayOutputStream()
    Using.resource(stream(index))(in =>
      ScipTextFill
        .fill(in, out)(_ => IO.pure(texts))
        .flatMap(_ => ScipIndexReader.readAll(ByteArrayInputStream(out.toByteArray)))
        .unsafeRunSync()
    )
  }
}
