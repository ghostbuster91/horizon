package horizon.occurrence

import scodec.bits.ByteVector
import scodec.codecs.vint
import weaver.SimpleIOSuite

import horizon.scip.Digest128
import horizon.scip.index.{Fixtures, ScipDocument, ScipOccurrence, ScipRange}

/** Round-trips the real index through the blob format.
  *
  * The property that matters is total fidelity: whatever survives into a blob is all the
  * precise position data Horizon will ever have for that file, because the tier-1 postings
  * keep counts and not ranges (spec §3). Anything silently dropped here is navigation that
  * quietly stops working inside one file, with nothing to compare against.
  */
object OccurrenceBlobSuite extends SimpleIOSuite {

  private val index = Fixtures.readAll("java-common.index.scip")

  private def document(suffix: String): ScipDocument =
    index.documents
      .find(_.relativePath.endsWith(suffix))
      .getOrElse(unexpected(s"no document ending in $suffix"))

  pureTest("every document of a real index round-trips exactly") {
    val mismatches = index.documents.flatMap { scipDocument =>
      val contents = OccurrenceBlobContents.of(scipDocument)
      OccurrenceBlob.decode(OccurrenceBlob.encode(contents)) match {
        case Left(error)                           => Some(s"${scipDocument.relativePath}: ${error.message}")
        case Right(decoded) if decoded != contents =>
          Some(s"${scipDocument.relativePath}: decoded contents differ")
        case Right(_) => None
      }
    }
    expect.same(Vector.empty, mismatches)
  }

  pureTest("the round trip covers the whole fixture, not a lucky subset") {
    // Guards against the suite above passing because `of` quietly produced nothing.
    val contents = index.documents.map(OccurrenceBlobContents.of)
    expect.same(848, contents.map(_.occurrences.size).sum) and
      expect.same(75, contents.map(_.localSymbols.size).sum)
  }

  pureTest("global symbol metadata is not duplicated into the blob") {
    // It belongs in Postgres: `symbol` plus `definition` (spec §3). Carrying it here as
    // well would be two sources of truth for a display name, and the blob is the one
    // nothing can correct.
    val contents = OccurrenceBlobContents.of(document("minimized/Methods.java"))
    expect.same(
      Vector("local 0", "local 1", "local 10"),
      contents.localSymbols.map(_.symbol).sorted.take(3)
    ) and
      expect(contents.localSymbols.forall(_.symbol.startsWith("local "))) and
      // The occurrences themselves keep every symbol, local and global alike — they are the
      // only record of where anything appears in this file.
      expect(contents.occurrences.exists(_.symbol.contains("java/lang/String#")))
  }

  pureTest("a local's metadata survives, because nothing else stores it") {
    // Spec §2: locals exist only inside the blob. If this were lost, hovering a variable
    // would show nothing at all.
    val contents = OccurrenceBlobContents.of(document("minimized/Methods.java"))
    val decoded  = roundTrip(contents)
    val local    = decoded.localSymbols
      .find(_.symbol == "local 0")
      .getOrElse(unexpected("local 0 did not survive the round trip"))
    expect.same(Some("value"), local.displayName) and
      expect.same(Some("int value"), local.signature) and
      expect.same(0, local.kindNum) and
      expect.same(Some("scip-java maven . . minimized/Methods#overload()."), local.enclosingSymbol)
  }

  pureTest("locals carry relationships too, and they survive") {
    // 5 of the 75 locals in the fixture have them. Dropping them would lose
    // find-implementations on an anonymous class, which is exactly where locals get
    // interesting.
    val withRelationships = index.documents
      .map(OccurrenceBlobContents.of)
      .flatMap(contents => roundTrip(contents).localSymbols)
      .filter(_.relationships.nonEmpty)
    expect.same(5, withRelationships.size) and
      expect(withRelationships.flatMap(_.relationships).exists(_.isImplementation))
  }

  pureTest("enclosing ranges survive in both directions") {
    // Measured across the fixture: 216 enclosing ranges start on their occurrence's own
    // line and 33 start *above* it — Lombok's generated members, attributed to the
    // annotation that produced them. So the delta has to be signed, and both signs are
    // real rather than defensive.
    val decoded =
      index.documents.map(scipDocument => roundTrip(OccurrenceBlobContents.of(scipDocument)))
    val enclosing = decoded
      .flatMap(_.occurrences)
      .flatMap(occurrence =>
        occurrence.enclosingRange.map(occurrence.range.startLine -> _.startLine)
      )
    val methods = roundTrip(OccurrenceBlobContents.of(document("minimized/Methods.java")))
    expect.same(216, enclosing.count((occurrence, range) => range == occurrence)) and
      expect.same(33, enclosing.count((occurrence, range) => range < occurrence)) and
      expect.same(0, enclosing.count((occurrence, range) => range > occurrence)) and
      expect.same(
        Some(ScipRange(2, 0, 27, 1)),
        methods.occurrences
          .find(_.symbol == "scip-java maven . . minimized/Methods#")
          .flatMap(_.enclosingRange)
      )
  }

  pureTest("multi-line occurrence ranges survive") {
    val decoded = roundTrip(OccurrenceBlobContents.of(document("minimized/LombokBuilder.java")))
    expect.same(6, decoded.occurrences.count(!_.range.isSingleLine)) and
      expect(decoded.occurrences.exists(_.range == ScipRange(2, 15, 3, 11)))
  }

  pureTest("the encoding is a deterministic function of the document") {
    // Re-ingesting an unchanged file must produce identical bytes: it is what lets a
    // re-upload be compared or deduplicated rather than assumed different, and it is why
    // the dictionary's frequency order has a lexicographic tie-break.
    val contents = OccurrenceBlobContents.of(document("minimized/InnerClasses.java"))
    expect.same(OccurrenceBlob.encode(contents), OccurrenceBlob.encode(contents))
  }

  pureTest("input order does not change the output") {
    // The reader is explicit that document order is nondeterministic (notes §1); occurrence
    // order within a document is not promised either, so the format canonicalizes it.
    val contents = OccurrenceBlobContents.of(document("minimized/Methods.java"))
    val shuffled = contents.copy(occurrences = contents.occurrences.reverse)
    expect.same(OccurrenceBlob.encode(contents), OccurrenceBlob.encode(shuffled)) and
      expect.same(roundTrip(contents).occurrences, roundTrip(shuffled).occurrences)
  }

  pureTest("the framing is pinned: changing it is a migration") {
    // A digest of the *uncompressed* body, so a zstd upgrade that legitimately changes the
    // compressed bytes does not fire this, but a reordered field or a different delta base
    // does. If this test breaks, bump OccurrenceBlob.FormatVersion and plan a re-ingest —
    // blobs already in object storage were written by the old framing.
    val body = OccurrenceBlob.body(OccurrenceBlobContents.of(document("minimized/Methods.java")))
    expect.same("d0199a675321395b49c1d2e079e546cf", Digest128.sha256(body).toHex)
  }

  pureTest("the header is readable without decompressing anything") {
    val blob = OccurrenceBlob.encode(OccurrenceBlobContents.of(document("minimized/Methods.java")))
    expect.same(OccurrenceBlob.Magic, blob.take(4)) and
      expect.same(OccurrenceBlob.FormatVersion, blob(4)) and
      // zstd earned its place on this document.
      expect.same(1.toByte, blob(5))
  }

  pureTest("compression is skipped when it would make the blob bigger") {
    // True of any nearly-empty file, and a format that always compressed would store a
    // zstd frame larger than its payload.
    val tiny = OccurrenceBlobContents(
      occurrences =
        Vector(ScipOccurrence(ScipRange(0, 0, 0, 1), "scip-java maven . . A#", 1, None)),
      localSymbols = Vector.empty
    )
    val blob = OccurrenceBlob.encode(tiny)
    expect.same(0.toByte, blob(5)) and
      expect.same(Right(tiny), OccurrenceBlob.decode(blob))
  }

  pureTest("an empty document is a valid blob") {
    // A file of comments has no occurrences, and ingest must not have to special-case it.
    val empty = OccurrenceBlobContents(Vector.empty, Vector.empty)
    expect.same(Right(empty), OccurrenceBlob.decode(OccurrenceBlob.encode(empty)))
  }

  pureTest("occurrences can be read for one viewport (spec §6)") {
    val decoded  = roundTrip(OccurrenceBlobContents.of(document("minimized/Methods.java")))
    val viewport = decoded.inLines(7, 9)
    expect(viewport.nonEmpty) and
      expect(
        viewport.forall(occurrence =>
          occurrence.range.startLine >= 7 && occurrence.range.startLine <= 9
        )
      ) and
      expect.same(
        decoded.occurrences.count(o => o.range.startLine >= 7 && o.range.startLine <= 9),
        viewport.size
      ) and
      expect.same(Vector.empty, decoded.inLines(1000, 2000)) and
      expect.same(decoded.occurrences.size, decoded.inLines(0, 10000).size)
  }

  pureTest("something that is not a blob is refused, not guessed at") {
    expect.same(
      Left(OccurrenceBlobError.NotABlob),
      OccurrenceBlob.decode(ByteVector.fill(32)(7))
    ) and
      expect.same(
        Left(OccurrenceBlobError.Malformed("shorter than a header")),
        OccurrenceBlob.decode(ByteVector.empty)
      )
  }

  pureTest("a blob from a newer format says so rather than reporting corruption") {
    val blob = OccurrenceBlob.encode(OccurrenceBlobContents.of(document("minimized/Methods.java")))
    expect.same(
      Left(OccurrenceBlobError.UnsupportedVersion(99)),
      OccurrenceBlob.decode(blob.update(4, 99.toByte))
    )
  }

  pureTest("a truncated blob is malformed, not a short occurrence list") {
    // The failure mode to avoid: a half-read blob that decodes into fewer occurrences and
    // looks like a file with less code in it.
    val blob =
      OccurrenceBlob.encode(OccurrenceBlobContents.of(document("minimized/InnerClasses.java")))
    val decoded = OccurrenceBlob.decode(blob.dropRight(20))
    expect(decoded.left.exists(_.isInstanceOf[OccurrenceBlobError.Malformed]))
  }

  pureTest("a symbol ref outside the dictionary is caught") {
    // Framed by hand, because a correct encoder cannot produce it — and a blob with a bit
    // flipped in the wrong place must not resolve to whatever symbol that index happens
    // to hit.
    val wire = WireBody(
      symbols = Vector("scip-java maven . . A#"),
      occurrences = Vector(
        WireOccurrence(
          range = WireRange(startLineDelta = 0, startCharacter = 0, lineSpan = 0, endCharacter = 1),
          symbolRef = 9,
          roles = 1,
          enclosing = None
        )
      ),
      locals = Vector.empty
    )
    expect.same(
      Left(OccurrenceBlobError.Malformed("symbol ref 9 outside dictionary of 1")),
      OccurrenceBlob.decode(uncompressed(WireBody.codec.encode(wire).require.bytes))
    )
  }

  pureTest("a corrupt count cannot make the decoder allocate the world") {
    // Blobs arrive from object storage over the network, and spec §6 treats the read path
    // as a denial-of-service surface. An element count from a flipped byte must fail on
    // the bits that are not there rather than after reserving room for four billion
    // occurrences — which is the scodec decoder's own behaviour, so the format no longer
    // carries a bounds check of its own.
    val payload = (vint.encode(0).require ++ vint.encode(Int.MaxValue).require).bytes
    val decoded = OccurrenceBlob.decode(uncompressed(payload))
    expect(decoded.left.exists(_.isInstanceOf[OccurrenceBlobError.Malformed]))
  }

  pureTest("a corrupt header payloadSize cannot OOM the zstd decoder") {
    val valid       = OccurrenceBlob.encode(OccurrenceBlobContents.of(document("minimized/Methods.java")))
    val hugeHeader  = valid.take(6) ++ ByteVector.fromInt(Int.MaxValue) ++ valid.drop(10)
    val negHeader   = valid.take(6) ++ ByteVector.fromInt(-1) ++ valid.drop(10)
    val rawMismatch =
      OccurrenceBlob.Magic ++ ByteVector(OccurrenceBlob.FormatVersion, 0) ++
        ByteVector.fromInt(999) ++ ByteVector(1, 2, 3)
    val validBody = OccurrenceBlob.body(OccurrenceBlobContents(Vector.empty, Vector.empty))
    val trailing  = uncompressed(validBody ++ ByteVector(0x42))
    val emptyZstd =
      OccurrenceBlob.Magic ++ ByteVector(OccurrenceBlob.FormatVersion, 1) ++
        ByteVector.fromInt(16)

    expect(
      OccurrenceBlob.decode(hugeHeader).left.exists(_.isInstanceOf[OccurrenceBlobError.Malformed])
    ) and
      expect(
        OccurrenceBlob.decode(negHeader).left.exists(_.isInstanceOf[OccurrenceBlobError.Malformed])
      ) and
      expect(
        OccurrenceBlob
          .decode(rawMismatch)
          .left
          .exists(_.isInstanceOf[OccurrenceBlobError.Malformed])
      ) and
      expect(
        OccurrenceBlob.decode(trailing).left.exists(_.isInstanceOf[OccurrenceBlobError.Malformed])
      ) and
      expect(
        OccurrenceBlob.decode(emptyZstd).left.exists(_.isInstanceOf[OccurrenceBlobError.Malformed])
      )
  }

  /** A blob carrying `payload` with compression switched off, for the cases a correct
    * encoder will not produce.
    */
  private def uncompressed(payload: ByteVector): ByteVector =
    OccurrenceBlob.Magic ++
      ByteVector(OccurrenceBlob.FormatVersion, 0) ++
      ByteVector.fromInt(payload.size.toInt) ++
      payload

  private def roundTrip(contents: OccurrenceBlobContents): OccurrenceBlobContents =
    OccurrenceBlob.decode(OccurrenceBlob.encode(contents)) match {
      case Right(decoded) => decoded
      case Left(error)    => unexpected(error.message)
    }
}
