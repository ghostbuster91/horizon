package horizon.occurrence

import horizon.scip.index.Fixtures

import java.nio.charset.StandardCharsets.UTF_8

/** Spec §8, item 3: validate the tier-1 compression claim, and measure the
  * symbol-dictionary win on one large document.
  *
  * Both claims in spec §3 are quantitative, and until now there was nothing to measure
  * them with. The assertions below are deliberately loose — the point is to catch the
  * claim *inverting*, which is what would make the storage design wrong, not to pin a
  * ratio produced by 26 small Java files. The measured figures are recorded in
  * docs/scip-notes.md §10 and in the commit that added this file; they are weaker than one
  * might hope, and that is worth knowing before anyone leans harder on them.
  */
class StorageClaimsTest extends munit.FunSuite:

  private val index = Fixtures.readAll("java-common.index.scip")

  private val contents = index.documents.map(OccurrenceBlobContents.of)

  test("tier 1 stores fewer rows than there are occurrences (spec §3)"):
    // The claim: one row per (symbol, document) rather than per occurrence is what keeps
    // Postgres from holding tens of millions of rows per snapshot.
    val occurrences = contents.map(_.occurrences.size).sum
    val postings    = contents.map(_.occurrences.map(_.symbol).distinct.size).sum

    assertEquals(occurrences, 848)
    assertEquals(postings, 467)
    // 1.82x on this corpus. Honest reading: the direction is confirmed, the magnitude is
    // not — these are minimized test files where most symbols appear once or twice. A
    // service with real call sites repeats symbols far more, and the tier-1 win grows with
    // exactly that. What the test actually guarantees is that tier 1 is never *larger*
    // than the occurrence list, which is the property the schema depends on.
    assert(postings < occurrences, s"$postings postings for $occurrences occurrences")

  test("interning symbols within a document is the biggest single win (notes §10)"):
    // SCIP repeats the full qualified symbol string on every occurrence and does no
    // interning at all, so this is the measurement behind "symbol text dominates".
    val repeated = contents.map(_.occurrences.map(_.symbol.getBytes(UTF_8).length.toLong).sum).sum
    val distinct = contents
      .map(_.occurrences.map(_.symbol).distinct.map(_.getBytes(UTF_8).length.toLong).sum)
      .sum

    assertEquals(repeated, 34907L)
    assertEquals(distinct, 20079L)
    // 42.5% of the symbol bytes are pure repetition, before compression touches them.
    assert(distinct * 100 / repeated < 70, s"interning saved only ${100 - distinct * 100 / repeated}%")

  test("the blob is a fraction of the document it came from"):
    // End to end: what one document costs in object storage versus what the indexer
    // emitted for it. Compared against the SCIP document *without* its embedded source
    // text, because Horizon never stores that (notes §4) and including it would flatter
    // the format for free.
    val largest = contents.maxBy(_.occurrences.size)
    val blob    = OccurrenceBlob.encode(largest)
    val body    = OccurrenceBlob.body(largest)

    assertEquals(largest.occurrences.size, 149)
    // Measured: 4,151 bytes framed, 1,470 after zstd, against 14,309 bytes for the
    // indexer's own encoding of the same document with its embedded text removed. Part of
    // that gap is global `SymbolInformation` that Horizon stores in Postgres rather than
    // here, so it is not all compression — see docs/scip-notes.md §10. The bounds below
    // are regression guards with headroom, not the measurement.
    assert(body.length < 5000, s"body is ${body.length} bytes")
    assert(blob.length < 2000, s"blob is ${blob.length} bytes")
    assert(blob.length < body.length / 2, s"zstd returned ${blob.length} of ${body.length}")

  test("every document's blob is smaller than its repeated symbol text alone"):
    // The weakest statement that still has teeth: whatever else the format costs, no
    // document ends up paying more than the bytes SCIP spent repeating symbol strings for
    // it. A regression in the dictionary — assigning per-occurrence ids, say — breaks this
    // without breaking a round trip.
    val worse = contents.filter: document =>
      val repeated = document.occurrences.map(_.symbol.getBytes(UTF_8).length).sum
      document.occurrences.nonEmpty && OccurrenceBlob.encode(document).length >= repeated
    assertEquals(worse.size, 0, s"${worse.size} documents encoded larger than their symbol text")
