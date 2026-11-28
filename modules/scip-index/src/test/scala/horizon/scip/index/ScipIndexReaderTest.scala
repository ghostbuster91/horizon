package horizon.scip.index

import java.io.{ByteArrayInputStream, InputStream}
import scala.util.Using

/** Reads a real aggregated index — unmodified scip-java output, see
  * `src/test/resources/README.md` — and pins what it contains.
  *
  * The numbers here are deliberately exact. They are the fixture's description of the
  * wire format, so a change in any of them is a change in what the indexer emits, and
  * that is precisely the event [[docs/scip-notes.md]] exists to catch.
  */
class ScipIndexReaderTest extends munit.FunSuite:

  private val index: ScipIndex = Fixtures.readAll("java-common.index.scip")

  private def document(suffix: String): ScipDocument =
    index.documents
      .find(_.relativePath.endsWith(suffix))
      .getOrElse(fail(s"no document ending in $suffix"))

  test("the metadata-only leading Index becomes the snapshot identity"):
    assertEquals(index.metadata.tool.name, "scip-java")
    assert(index.metadata.tool.version.nonEmpty)
    // Kept verbatim, as the build machine wrote it: resolving it against a repo root is
    // ingest's job (spec §4), and a reader that normalized it would hide the guess.
    assert(
      index.metadata.projectRoot.startsWith("file:///"),
      s"project_root is `file:///abs/path` (notes §15), got: ${index.metadata.projectRoot}"
    )

  test("external_symbols is empty — Horizon is the join (notes §2)"):
    // The tripwire for the product thesis. If this ever fires, the indexer started
    // resolving cross-repo symbols itself and spec §1 needs rereading.
    assertEquals(index.externalSymbolCount, 0)

  test("every document in the stream is read"):
    assertEquals(index.documents.size, 26)
    assertEquals(index.documents.map(_.occurrences.size).sum, 848)
    assertEquals(index.documents.map(_.symbols.size).sum, 276)
    assertEquals(index.documents.flatMap(_.symbols).map(_.relationships.size).sum, 48)

  test("documents carry a language string, not the Language enum (notes §15)"):
    assertEquals(index.documents.flatMap(_.language).distinct, Vector("java"))

  test("only the Definition role bit is ever set (notes §5)"):
    val roles = index.documents.flatMap(_.occurrences).map(_.symbolRoles).distinct.sorted
    assertEquals(roles, Vector(0, 1))
    assertEquals(index.documents.flatMap(_.occurrences).count(_.isDefinition), 276)

  test("ranges come back as the two typed forms, mostly single-line (notes §6)"):
    val ranges = index.documents.flatMap(_.occurrences).map(_.range)
    assertEquals(ranges.count(_.isSingleLine), 842)
    assertEquals(ranges.count(!_.isSingleLine), 6)

  test("a multi-line range keeps both of its lines"):
    // Lombok's generated builder: the whole annotation spans two lines, so every symbol
    // it generates is attributed to the same multi-line range.
    val multiLine = document("minimized/LombokBuilder.java").occurrences
      .filterNot(_.range.isSingleLine)
    assertEquals(multiLine.size, 6)
    assertEquals(
      multiLine.head.range,
      ScipRange(startLine = 2, startCharacter = 15, endLine = 3, endCharacter = 11)
    )
    assertEquals(multiLine.head.symbol, "scip-java maven . . minimized/Hello#HelloBuilder#")

  test("a definition occurrence carries its symbol, role and enclosing range"):
    val occurrences = document("minimized/Methods.java").occurrences
    assertEquals(occurrences.size, 48)
    val classDefinition = occurrences.head
    assertEquals(classDefinition.symbol, "scip-java maven . . minimized/Methods#")
    assertEquals(classDefinition.range, ScipRange(2, 13, 2, 20))
    assert(classDefinition.isDefinition)
    // The class body, which is what makes "jump to the definition and show its extent"
    // possible without re-parsing the source.
    assertEquals(classDefinition.enclosingRange, Some(ScipRange(2, 0, 27, 1)))

  test("a reference into a dependency carries full coordinates and no enclosing range"):
    // The outbound half of spec §7: this repo has no maven-publish, so its own symbols
    // are sentinels — but its references out to the JDK are fully qualified, and that is
    // what makes a leaf repo navigable into its dependencies.
    val jdkReference = document("minimized/Methods.java").occurrences
      .find(_.symbol.contains("java/lang/String#"))
      .getOrElse(fail("no reference to java/lang/String#"))
    assertEquals(jdkReference.symbol, "scip-java maven jdk 21 java/lang/String#")
    assert(!jdkReference.isDefinition)
    assertEquals(jdkReference.enclosingRange, None)

  test("SymbolInformation keeps the numeric kind, display name and signature (notes §14)"):
    val symbols = document("minimized/Methods.java").symbols
    assertEquals(symbols.size, 18)
    val methods = symbols
      .find(_.symbol == "scip-java maven . . minimized/Methods#")
      .getOrElse(fail("no SymbolInformation for minimized/Methods#"))
    assertEquals(methods.kindNum, 7)
    assertEquals(methods.displayName, Some("Methods"))
    assertEquals(methods.signature, Some("public class Methods"))
    assertEquals(methods.documentation, Vector.empty)
    assertEquals(methods.relationships, Vector.empty)

  test("overloads are distinguished only by their (+N) ordinal (notes §12)"):
    // No parameter types anywhere in the symbol: the two signatures differ, the symbols
    // differ only by the ordinal. This is the renumbering hazard spec §2 answers with
    // exact resolution against immutable releases.
    val overloads = document("minimized/Methods.java").symbols
      .filter(_.displayName.contains("overload"))
      .map(s => (s.symbol, s.kindNum, s.signature))
    assertEquals(
      overloads,
      Vector(
        ("scip-java maven . . minimized/Methods#overload().", 26, Some("private int overload(int value)")),
        ("scip-java maven . . minimized/Methods#overload(+1).", 26, Some("private String overload(String value)"))
      )
    )

  test("enclosing_symbol is set for locals and for nothing else (notes §13)"):
    // Which makes it a cheap, parse-free test for "this symbol is document-scoped and
    // must not reach the global symbol table" (notes §7, spec §2).
    val misattributed = index.documents
      .flatMap(_.symbols)
      .filter(s => s.enclosingSymbol.isDefined != s.symbol.startsWith("local "))
      .map(_.symbol)
    assertEquals(misattributed, Vector.empty)

  test("a local's enclosing symbol is the definition it belongs to"):
    val local = document("minimized/Methods.java").symbols
      .find(_.symbol == "local 0")
      .getOrElse(fail("no SymbolInformation for local 0"))
    assertEquals(local.displayName, Some("value"))
    assertEquals(local.signature, Some("int value"))
    assertEquals(local.enclosingSymbol, Some("scip-java maven . . minimized/Methods#overload()."))

  test("relationships model supertypes, overrides and the synthesized inverses (notes §13)"):
    val overrides = document("minimized/Overrides.java").symbols

    val subclass = overrides
      .find(_.symbol == "scip-java maven . . minimized/Overrides#Child#")
      .getOrElse(fail("no SymbolInformation for Overrides#Child#"))
    assertEquals(
      subclass.relationships,
      Vector(
        Relationship(
          symbol = "scip-java maven . . minimized/Overrides#",
          isReference = false,
          isImplementation = true,
          isTypeDefinition = false,
          isDefinition = false
        )
      )
    )

    // An override is is_implementation *and* is_reference, and the aggregator also writes
    // the inverse edge (parent -> child), which is what makes find-implementations work
    // without a recursive query.
    val parentMethod = overrides
      .find(_.symbol == "scip-java maven . . minimized/Overrides#stuff().")
      .getOrElse(fail("no SymbolInformation for Overrides#stuff()."))
    assertEquals(
      parentMethod.relationships,
      Vector(
        Relationship(
          symbol = "scip-java maven . . minimized/Overrides#Child#stuff().",
          isReference = true,
          isImplementation = true,
          isTypeDefinition = false,
          isDefinition = false
        )
      )
    )

  test("documentation is read when the source had javadoc"):
    val documented = document("minimized/Docstrings.java").symbols
      .find(_.symbol == "scip-java maven . . minimized/Docstrings#")
      .getOrElse(fail("no SymbolInformation for Docstrings#"))
    assertEquals(documented.documentation, Vector("Example class docstring. "))

  test("Document.text is surfaced when the build enabled it (notes §4)"):
    // Horizon reads contents from the git mirror regardless — but the field being
    // readable keeps the door open for the blob-sha cross-check of spec §4.
    assertEquals(index.documents.count(_.text.isDefined), 26)
    assert(document("minimized/Methods.java").text.exists(_.contains("class Methods")))

  test("documents are pulled one at a time, not materialized up front"):
    // The guarantee that makes a hundreds-of-megabyte index ingestible (notes §1, §10):
    // a reader that needed the whole stream could not return a document from a prefix of
    // it. Truncating mid-stream must therefore still yield documents, and then fail
    // loudly rather than report a short index as complete.
    val bytes = Fixtures.bytes("java-common.index.scip")
    val prefix = bytes.take(bytes.length / 2)
    val reader = ScipIndexReader.open(ByteArrayInputStream(prefix)) match
      case Right(reader) => reader
      case Left(error)   => fail(s"metadata should still be readable: ${error.message}")

    var read  = 0
    var error = Option.empty[ScipIndexError]
    while error.isEmpty && read < 26 do
      reader.nextDocument() match
        case Right(Some(_)) => read += 1
        case Right(None)    => fail("truncated stream reported a clean end of input")
        case Left(failure)  => error = Some(failure)

    assert(read > 0, "no document was delivered from the truncated prefix")
    assert(read < 26, s"the prefix should not contain every document, read $read")
    assert(
      error.exists(_.isInstanceOf[ScipIndexError.Malformed]),
      s"expected a Malformed error at the cut, got $error"
    )

object Fixtures:

  def bytes(name: String): Array[Byte] =
    Using.resource(stream(name))(_.readAllBytes())

  def stream(name: String): InputStream =
    val in = getClass.getResourceAsStream(s"/$name")
    require(in != null, s"missing test resource: $name")
    in

  def readAll(name: String): ScipIndex =
    Using.resource(stream(name))(ScipIndexReader.readAll) match
      case Right(index) => index
      case Left(error)  => throw AssertionError(s"$name did not parse: ${error.message}")
