package horizon.occurrence

import horizon.scip.Digest128
import horizon.scip.index.{Fixtures, ScipDocument, ScipOccurrence, ScipRange}

import com.google.protobuf.CodedOutputStream
import java.io.ByteArrayOutputStream

/** Round-trips the real index through the blob format.
  *
  * The property that matters is total fidelity: whatever survives into a blob is all the
  * precise position data Horizon will ever have for that file, because the tier-1 postings
  * keep counts and not ranges (spec §3). Anything silently dropped here is navigation that
  * quietly stops working inside one file, with nothing to compare against.
  */
class OccurrenceBlobTest extends munit.FunSuite:

  private val index = Fixtures.readAll("java-common.index.scip")

  private def document(suffix: String): ScipDocument =
    index.documents
      .find(_.relativePath.endsWith(suffix))
      .getOrElse(fail(s"no document ending in $suffix"))

  test("every document of a real index round-trips exactly"):
    val mismatches = index.documents.flatMap: scipDocument =>
      val contents = OccurrenceBlobContents.of(scipDocument)
      OccurrenceBlob.decode(OccurrenceBlob.encode(contents)) match
        case Left(error)                        => Some(s"${scipDocument.relativePath}: ${error.message}")
        case Right(decoded) if decoded != contents =>
          Some(s"${scipDocument.relativePath}: decoded contents differ")
        case Right(_) => None
    assertEquals(mismatches, Vector.empty)

  test("the round trip covers the whole fixture, not a lucky subset"):
    // Guards against the suite above passing because `of` quietly produced nothing.
    val contents = index.documents.map(OccurrenceBlobContents.of)
    assertEquals(contents.map(_.occurrences.size).sum, 848)
    assertEquals(contents.map(_.localSymbols.size).sum, 75)

  test("global symbol metadata is not duplicated into the blob"):
    // It belongs in Postgres: `symbol` plus `definition` (spec §3). Carrying it here as
    // well would be two sources of truth for a display name, and the blob is the one
    // nothing can correct.
    val contents = OccurrenceBlobContents.of(document("minimized/Methods.java"))
    assertEquals(contents.localSymbols.map(_.symbol).sorted.take(3), Vector("local 0", "local 1", "local 10"))
    assert(
      contents.localSymbols.forall(_.symbol.startsWith("local ")),
      "a global symbol's metadata was stored in the blob"
    )
    // The occurrences themselves keep every symbol, local and global alike — they are the
    // only record of where anything appears in this file.
    assert(contents.occurrences.exists(_.symbol.contains("java/lang/String#")))

  test("a local's metadata survives, because nothing else stores it"):
    // Spec §2: locals exist only inside the blob. If this were lost, hovering a variable
    // would show nothing at all.
    val contents = OccurrenceBlobContents.of(document("minimized/Methods.java"))
    val decoded  = roundTrip(contents)
    val local = decoded.localSymbols
      .find(_.symbol == "local 0")
      .getOrElse(fail("local 0 did not survive the round trip"))
    assertEquals(local.displayName, Some("value"))
    assertEquals(local.signature, Some("int value"))
    assertEquals(local.kindNum, 0)
    assertEquals(local.enclosingSymbol, Some("scip-java maven . . minimized/Methods#overload()."))

  test("locals carry relationships too, and they survive"):
    // 5 of the 75 locals in the fixture have them. Dropping them would lose
    // find-implementations on an anonymous class, which is exactly where locals get
    // interesting.
    val withRelationships = index.documents
      .map(OccurrenceBlobContents.of)
      .flatMap(contents => roundTrip(contents).localSymbols)
      .filter(_.relationships.nonEmpty)
    assertEquals(withRelationships.size, 5)
    assert(
      withRelationships.flatMap(_.relationships).exists(_.isImplementation),
      "no surviving local relationship is an implementation edge"
    )

  test("enclosing ranges survive in both directions"):
    // Measured across the fixture: 216 enclosing ranges start on their occurrence's own
    // line and 33 start *above* it — Lombok's generated members, attributed to the
    // annotation that produced them. So the delta has to be signed, and both signs are
    // real rather than defensive.
    val decoded = index.documents.map(scipDocument => roundTrip(OccurrenceBlobContents.of(scipDocument)))
    val enclosing = decoded
      .flatMap(_.occurrences)
      .flatMap(occurrence => occurrence.enclosingRange.map(occurrence.range.startLine -> _.startLine))
    assertEquals(enclosing.count((occurrence, range) => range == occurrence), 216)
    assertEquals(enclosing.count((occurrence, range) => range < occurrence), 33)
    assertEquals(enclosing.count((occurrence, range) => range > occurrence), 0)

    val methods = roundTrip(OccurrenceBlobContents.of(document("minimized/Methods.java")))
    assertEquals(
      methods.occurrences.find(_.symbol == "scip-java maven . . minimized/Methods#").flatMap(_.enclosingRange),
      Some(ScipRange(2, 0, 27, 1))
    )

  test("multi-line occurrence ranges survive"):
    val decoded = roundTrip(OccurrenceBlobContents.of(document("minimized/LombokBuilder.java")))
    assertEquals(decoded.occurrences.count(!_.range.isSingleLine), 6)
    assert(decoded.occurrences.exists(_.range == ScipRange(2, 15, 3, 11)))

  test("the encoding is a deterministic function of the document"):
    // Re-ingesting an unchanged file must produce identical bytes: it is what lets a
    // re-upload be compared or deduplicated rather than assumed different, and it is why
    // the dictionary's frequency order has a lexicographic tie-break.
    val contents = OccurrenceBlobContents.of(document("minimized/InnerClasses.java"))
    assertEquals(OccurrenceBlob.encode(contents).toVector, OccurrenceBlob.encode(contents).toVector)

  test("input order does not change the output"):
    // The reader is explicit that document order is nondeterministic (notes §1); occurrence
    // order within a document is not promised either, so the format canonicalizes it.
    val contents = OccurrenceBlobContents.of(document("minimized/Methods.java"))
    val shuffled = contents.copy(occurrences = contents.occurrences.reverse)
    assertEquals(OccurrenceBlob.encode(shuffled).toVector, OccurrenceBlob.encode(contents).toVector)
    assertEquals(roundTrip(shuffled).occurrences, roundTrip(contents).occurrences)

  test("the framing is pinned: changing it is a migration"):
    // A digest of the *uncompressed* body, so a zstd upgrade that legitimately changes the
    // compressed bytes does not fire this, but a reordered field or a different delta base
    // does. If this test breaks, bump OccurrenceBlob.FormatVersion and plan a re-ingest —
    // blobs already in object storage were written by the old framing.
    val body = OccurrenceBlob.body(OccurrenceBlobContents.of(document("minimized/Methods.java")))
    assertEquals(Digest128.sha256(body).toHex, "262ff294c87be632c7a613d9fdb05419")

  test("the header is readable without decompressing anything"):
    val blob = OccurrenceBlob.encode(OccurrenceBlobContents.of(document("minimized/Methods.java")))
    assertEquals(blob.take(4).toVector, OccurrenceBlob.Magic.toVector)
    assertEquals(blob(4), OccurrenceBlob.FormatVersion)
    // zstd earned its place on this document.
    assertEquals(blob(5), 1.toByte)

  test("compression is skipped when it would make the blob bigger"):
    // True of any nearly-empty file, and a format that always compressed would store a
    // zstd frame larger than its payload.
    val tiny = OccurrenceBlobContents(
      occurrences = Vector(ScipOccurrence(ScipRange(0, 0, 0, 1), "scip-java maven . . A#", 1, None)),
      localSymbols = Vector.empty
    )
    val blob = OccurrenceBlob.encode(tiny)
    assertEquals(blob(5), 0.toByte, "codec 0 is uncompressed")
    assertEquals(OccurrenceBlob.decode(blob), Right(tiny))

  test("an empty document is a valid blob"):
    // A file of comments has no occurrences, and ingest must not have to special-case it.
    val empty = OccurrenceBlobContents(Vector.empty, Vector.empty)
    assertEquals(OccurrenceBlob.decode(OccurrenceBlob.encode(empty)), Right(empty))

  test("occurrences can be read for one viewport (spec §6)"):
    val decoded = roundTrip(OccurrenceBlobContents.of(document("minimized/Methods.java")))
    val viewport = decoded.inLines(7, 9)
    assert(viewport.nonEmpty)
    assert(
      viewport.forall(occurrence => occurrence.range.startLine >= 7 && occurrence.range.startLine <= 9),
      viewport.map(_.range).toString
    )
    assertEquals(viewport.size, decoded.occurrences.count(o => o.range.startLine >= 7 && o.range.startLine <= 9))
    assertEquals(decoded.inLines(1000, 2000), Vector.empty)
    assertEquals(decoded.inLines(0, 10000).size, decoded.occurrences.size)

  test("something that is not a blob is refused, not guessed at"):
    assertEquals(OccurrenceBlob.decode(Array.fill[Byte](32)(7)), Left(OccurrenceBlobError.NotABlob))
    assertEquals(
      OccurrenceBlob.decode(Array.empty),
      Left(OccurrenceBlobError.Malformed("shorter than a header"))
    )

  test("a blob from a newer format says so rather than reporting corruption"):
    val blob = OccurrenceBlob.encode(OccurrenceBlobContents.of(document("minimized/Methods.java")))
    blob(4) = 99
    assertEquals(OccurrenceBlob.decode(blob), Left(OccurrenceBlobError.UnsupportedVersion(99)))

  test("a truncated blob is malformed, not a short occurrence list"):
    // The failure mode to avoid: a half-read blob that decodes into fewer occurrences and
    // looks like a file with less code in it.
    val blob    = OccurrenceBlob.encode(OccurrenceBlobContents.of(document("minimized/InnerClasses.java")))
    val decoded = OccurrenceBlob.decode(blob.take(blob.length - 20))
    assert(decoded.left.exists(_.isInstanceOf[OccurrenceBlobError.Malformed]), decoded.toString)

  test("a symbol ref outside the dictionary is caught"):
    // Hand-framed, because a correct encoder cannot produce it — and a blob with a bit
    // flipped in the wrong place must not resolve to whatever symbol that index happens
    // to hit.
    val body   = ByteArrayOutputStream()
    val writer = CodedOutputStream.newInstance(body)
    writer.writeUInt32NoTag(1)                      // one dictionary entry
    writer.writeStringNoTag("scip-java maven . . A#")
    writer.writeUInt32NoTag(1)                      // one occurrence
    writer.writeUInt32NoTag(0)                      // start line delta
    writer.writeUInt32NoTag(0)                      // start character
    writer.writeUInt32NoTag(0)                      // end line delta
    writer.writeUInt32NoTag(1)                      // end character
    writer.writeUInt32NoTag(9)                      // symbol ref — out of range
    writer.writeUInt32NoTag(1)                      // roles
    writer.writeBoolNoTag(false)                    // no enclosing range
    writer.writeUInt32NoTag(0)                      // no locals
    writer.flush()

    val payload = body.toByteArray
    val blob    = ByteArrayOutputStream()
    blob.write(OccurrenceBlob.Magic)
    blob.write(OccurrenceBlob.FormatVersion.toInt)
    blob.write(0)                                   // codec 0 = uncompressed
    blob.write((payload.length >>> 24) & 0xff)
    blob.write((payload.length >>> 16) & 0xff)
    blob.write((payload.length >>> 8) & 0xff)
    blob.write(payload.length & 0xff)
    blob.write(payload)

    assertEquals(
      OccurrenceBlob.decode(blob.toByteArray),
      Left(OccurrenceBlobError.Malformed("symbol ref 9 outside dictionary of 1"))
    )

  private def roundTrip(contents: OccurrenceBlobContents): OccurrenceBlobContents =
    OccurrenceBlob.decode(OccurrenceBlob.encode(contents)) match
      case Right(decoded) => decoded
      case Left(error)    => fail(error.message)

  test("a corrupt count cannot make the decoder allocate the world"):
    // Blobs arrive from object storage over the network, and spec §6 treats the read path
    // as a denial-of-service surface. A flipped byte in a count must fail immediately
    // rather than after reserving room for four billion occurrences.
    val body   = ByteArrayOutputStream()
    val writer = CodedOutputStream.newInstance(body)
    writer.writeUInt32NoTag(0)            // empty dictionary
    writer.writeUInt32NoTag(Int.MaxValue) // ...and an occurrence count from a corrupt byte
    writer.flush()

    val payload = body.toByteArray
    val blob    = ByteArrayOutputStream()
    blob.write(OccurrenceBlob.Magic)
    blob.write(OccurrenceBlob.FormatVersion.toInt)
    blob.write(0) // codec 0 = uncompressed
    blob.write((payload.length >>> 24) & 0xff)
    blob.write((payload.length >>> 16) & 0xff)
    blob.write((payload.length >>> 8) & 0xff)
    blob.write(payload.length & 0xff)
    blob.write(payload)

    assertEquals(
      OccurrenceBlob.decode(blob.toByteArray),
      Left(OccurrenceBlobError.Malformed(s"occurrence count ${Int.MaxValue} exceeds the blob"))
    )
