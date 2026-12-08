package horizon.ingest

import cats.effect.{IO, Resource}
import skunk.codec.all.*
import skunk.implicits.*
import weaver.IOSuite

import horizon.db.*
import horizon.objects.ObjectKeys
import horizon.occurrence.SourceText
import horizon.scip.index.{Fixtures, RejectedRange, ScipDocument, ScipOccurrence, ScipRange}
import horizon.scip.{Digest128, RepoId, ScipSymbol, SymbolKeys}

/** Ingests the real aggregated index into a real database and checks what landed.
  *
  * Expected counts are derived from the fixture wherever the number is a property of the
  * index — a hardcoded 467 would pass for the wrong reason the day the fixture is
  * regenerated. The few literals are tripwires: if the fixture stops having 26 documents,
  * the derivations are measuring something else.
  *
  * One ingest is shared by every test through [[sharedResource]]. Booting a cluster and
  * loading 26 documents per assertion would cost far more than the assertions do, and the
  * ingest is a pure function of its inputs, so there is nothing for the tests to disturb.
  */
object SnapshotIngestSuite extends IOSuite {

  override type Res = Ingested

  override def sharedResource: Resource[IO, Res] =
    Resource.eval {
      for {
        harness <- IngestHarness.create("ingest")
        summary <- harness.ingest(IngestHarness.request(), index.documents)
      } yield Ingested(harness, summary)
    }

  private val index = IngestHarness.realIndex

  private def isGlobal(symbol: String): Boolean =
    ScipSymbol.parse(symbol).exists(_.isInstanceOf[ScipSymbol.Global])

  /** Every global symbol the index mentions, in any role. */
  private val mentionedGlobals: Vector[String] =
    index.documents
      .flatMap { document =>
        document.occurrences.map(_.symbol) ++
          document.symbols.map(_.symbol) ++
          document.symbols.flatMap(_.relationships.map(_.symbol))
      }
      .distinct
      .filter(isGlobal)

  private val globalDefinitions: Int =
    index.documents
      .map(
        _.occurrences.count(occurrence => occurrence.isDefinition && isGlobal(occurrence.symbol))
      )
      .sum

  private val distinctPostings: Int =
    index.documents.map(_.occurrences.map(_.symbol).filter(isGlobal).distinct.size).sum

  /** The `(document, symbol, references)` triples where the symbol is both defined and
    * used in that one file — the only shape in which `ref_count` and "number of
    * occurrences" are different numbers, since the defining occurrence is not a reference
    * to the symbol it defines.
    */
  private val definedAndUsedPostings: Vector[(String, String, Int)] =
    index.documents.flatMap { document =>
      globalGroups(document).toVector.collect {
        case (symbol, group) if group.exists(_.isDefinition) && group.sizeIs > 1 =>
          (
            ScipDocument.normalizePath(document.relativePath),
            symbol,
            group.count(occurrence => !occurrence.isDefinition)
          )
      }
    }

  /** Postings whose every occurrence is the definition, so they reference the symbol zero
    * times — the rows `V4` relaxed `CHECK (ref_count > 0)` for.
    */
  private val definitionOnlyPostings: Int =
    index.documents
      .map(document => globalGroups(document).count((_, group) => group.forall(_.isDefinition)))
      .sum

  private def globalGroups(document: ScipDocument): Map[String, Vector[ScipOccurrence]] =
    document.occurrences.filter(occurrence => isGlobal(occurrence.symbol)).groupBy(_.symbol)

  pureTest("the fixture is the index these numbers were derived from") {
    expect.all(
      index.documents.size == 26,
      globalDefinitions == 201,
      mentionedGlobals.sizeIs > 100,
      definitionOnlyPostings > 0,
      definedAndUsedPostings.nonEmpty
    )
  }

  test("every document becomes a row, with its blob, its source text and its git blob sha") {
    ingested =>
      val (harness, summary) = (ingested.harness, ingested.summary)
      for {
        documents  <- harness.count("document")
        withBlob   <- harness.count("document WHERE occurrence_blob_uri IS NOT NULL")
        withSource <- harness.count("document WHERE source_uri IS NOT NULL")
        withSha    <- harness.count("document WHERE git_blob_sha IS NOT NULL")
        keys       <- harness.objects.keys
      } yield expect.all(
        summary.documents == 26,
        summary.sources == 26,
        documents == 26L,
        withBlob == 26L,
        withSource == 26L,
        withSha == 26L,
        keys.count(_.contains("/occurrences/")) == 26,
        keys.count(_.contains("/sources/")) == 26,
        keys.size == 52
      )
  }

  test("the stored source is the document's text, and the sha and line count come from it") {
    ingested =>
      // ADR 0014: the index's text is the file, and the git blob sha and line count are
      // computed from it.
      val methods = index.documents
        .find(_.relativePath.endsWith("minimized/Methods.java"))
        .getOrElse(unexpected("no Methods.java in the fixture"))
      val source = methods.text.getOrElse(unexpected("the fixture carries text"))
      for {
        row <- ingested.harness.one(
                 sql"""SELECT source_uri, git_blob_sha, line_count FROM document
                       WHERE relative_path LIKE '%minimized/Methods.java'"""
                   .query(text.opt *: text.opt *: int4.opt)
               )
        (uri, sha, lines) = row
        stored           <- ingested.harness.objects.sourceAt(uri.getOrElse(unexpected("no source_uri")))
      } yield {
        val expected = SourceText.factsOf(source)
        expect.all(
          stored == source,
          sha.contains(expected.gitBlobSha),
          lines.contains(expected.lineCount),
          lines.contains(source.count(_ == '\n'))
        )
      }
  }

  test("a stored blob decodes to the occurrences of its document") { ingested =>
    val harness = ingested.harness
    // End to end for tier 2: the bytes in object storage are the ones the format
    // round-trips (spec §3), reachable from the row that names them.
    for {
      uri <- harness.one(
               sql"""SELECT occurrence_blob_uri FROM document
                           WHERE relative_path LIKE '%minimized/Methods.java'""".query(text)
             )
      contents <- harness.objects.blobAt(uri)
    } yield expect.all(
      contents.occurrences.size == 48,
      contents.localSymbols.size == 11
    )
  }

  test("global symbols are interned once each; locals never reach the table") { ingested =>
    val harness = ingested.harness
    // Locals are document-scoped and mean different things in different files (notes §7),
    // so a `local 0` row would be a symbol that resolves wrongly in every document but one.
    for {
      symbols <- harness.count("symbol")
      locals  <- harness.count("symbol WHERE symbol_text LIKE 'local %'")
    } yield expect.all(symbols == mentionedGlobals.size.toLong, locals == 0L)
  }

  test("definitions and postings match the index, counting only global symbols") { ingested =>
    val (harness, summary) = (ingested.harness, ingested.summary)
    for {
      definitions <- harness.count("definition")
      postings    <- harness.count("symbol_document")
    } yield expect.all(
      summary.definitions == globalDefinitions,
      summary.postings == distinctPostings,
      definitions == globalDefinitions.toLong,
      postings == distinctPostings.toLong
    )
  }

  test("a definition carries its range, enclosing range, signature and docs") { ingested =>
    val harness = ingested.harness
    harness
      .one(
        sql"""SELECT d.sl, d.sc, d.el, d.ec, d.enclosing_sl, d.enclosing_ec,
                     d.signature_text, d.documentation
                FROM definition d JOIN symbol s ON s.id = d.symbol_id
               WHERE s.symbol_text = 'scip-java maven . . minimized/Methods#'"""
          .query(int4 *: int4 *: int4 *: int4 *: int4 *: int4 *: text.opt *: _text)
      )
      .map {
        (
            startLine,
            startCharacter,
            endLine,
            endCharacter,
            enclosingLine,
            enclosingCharacter,
            signature,
            docs
        ) =>
          expect.all(
            (startLine, startCharacter, endLine, endCharacter) == (2, 13, 2, 20),
            (enclosingLine, enclosingCharacter) == (2, 1),
            signature == Some("public class Methods"),
            docs.flattenTo(List) == Nil
          )
      }
  }

  test("postings carry the version-stripped key the cross-repo query joins on") { ingested =>
    val harness = ingested.harness
    // §3 denormalizes symbol_key onto the posting so "who references this library symbol"
    // is one index range scan. If ingest wrote the wrong key there, every cross-repo
    // reference query would silently return nothing.
    harness
      .one(
        sql"""SELECT count(*) FROM symbol_document sd
                JOIN symbol s ON s.id = sd.symbol_id
               WHERE sd.symbol_key <> s.symbol_key""".query(int8)
      )
      .map(expect.same(0L, _))
  }

  test("a reference count is the number of references in that file") { ingested =>
    val harness  = ingested.harness
    val expected = index.documents
      .find(_.relativePath.endsWith("minimized/Methods.java"))
      .map(
        _.occurrences.count(occurrence =>
          occurrence.symbol == "scip-java maven jdk 21 java/lang/String#" && !occurrence.isDefinition
        )
      )
      .getOrElse(unexpected("no Methods.java in the fixture"))
    harness
      .one(
        sql"""SELECT sd.ref_count, sd.has_definition
                FROM symbol_document sd
                JOIN symbol s ON s.id = sd.symbol_id
                JOIN document d ON d.id = sd.document_id
               WHERE s.symbol_text = 'scip-java maven jdk 21 java/lang/String#'
                 AND d.relative_path LIKE '%minimized/Methods.java'""".query(int4 *: bool)
      )
      .map { (refCount, hasDefinition) =>
        // The JDK's String is referenced here and defined nowhere in this repository.
        expect.all(refCount == expected, !hasDefinition)
      }
  }

  test("the occurrence that defines a symbol is not a reference to it") { ingested =>
    val harness = ingested.harness
    // The rule is only visible where one file both defines and uses a symbol, and which
    // symbols those are is a property of the fixture — so ask it for its most-used such
    // posting instead of naming one that a regenerated fixture could quietly stop
    // covering.
    val (path, symbol, references) = definedAndUsedPostings
      .maxByOption(_._3)
      .getOrElse(unexpected("no fixture symbol is both defined and used in one file"))
    Sessions
      .single(harness.database.config)
      .use(
        _.unique(
          sql"""SELECT sd.ref_count, sd.has_definition
                  FROM symbol_document sd
                  JOIN symbol s ON s.id = sd.symbol_id
                  JOIN document d ON d.id = sd.document_id
                 WHERE s.symbol_text = $text AND d.relative_path = $text"""
            .query(int4 *: bool)
        )((symbol, path))
      )
      .map { (refCount, hasDefinition) =>
        // `references` is the group size less its one definition, so a `ref_count` that
        // still counted the definition would be exactly one too high here.
        expect.all(refCount == references, hasDefinition)
      }
  }

  test("a file that only defines a symbol posts no references at all") { ingested =>
    // The other half of the same rule, and the reason `V4` had to relax
    // `CHECK (ref_count > 0)`: a definition with no caller in its own file — which is most
    // definitions — is a legitimate posting of zero.
    ingested.harness
      .count("symbol_document WHERE ref_count = 0 AND has_definition")
      .map(expect.same(definitionOnlyPostings.toLong, _))
  }

  test("relationships are written for globals and skipped for locals") { ingested =>
    val harness = ingested.harness
    // A local's relationships live in the occurrence blob, because the local itself has no
    // row to hang them on.
    val expected = index.documents
      .flatMap(_.symbols)
      .filter(info => isGlobal(info.symbol))
      .flatMap(_.relationships.filter(relationship => isGlobal(relationship.symbol)))
      .size
    harness.count("symbol_relationship").map(expect.same(expected.toLong, _))
  }

  test("an override relationship keeps both of its flag bits") { ingested =>
    val harness = ingested.harness
    harness
      .one(
        sql"""SELECT r.flags
                FROM symbol_relationship r
                JOIN symbol f ON f.id = r.from_symbol_id
                JOIN symbol t ON t.id = r.to_symbol_id
               WHERE f.symbol_text = 'scip-java maven . . minimized/Overrides#Child#stuff().'
                 AND t.symbol_text = 'scip-java maven . . minimized/Overrides#stuff().'"""
          .query(int2)
      )
      // is_reference | is_implementation — an override is both (notes §13).
      .map(expect.same(3.toShort, _))
  }

  test("the leaf repository provides nothing and consumes the JDK (spec §7)") { ingested =>
    val harness = ingested.harness
    // The shape of most of the estate: no maven-publish, so its own symbols carry the
    // sentinel and nobody can link into it, while its outbound references are fully
    // qualified and navigable.
    for {
      provided <- harness.query(
                    sql"""SELECT p.name, p.version FROM package p
                            JOIN package_provided_by pp ON pp.package_id = p.id"""
                      .query(text *: text)
                  )
      consumed <- harness.query(
                    sql"""SELECT p.name, p.version FROM package p
                            JOIN package_consumed_by pc ON pc.package_id = p.id
                           ORDER BY p.name""".query(text *: text)
                  )
    } yield expect.all(provided == Nil, consumed == List(("jdk", "21")))
  }

  test("the sentinel ratio classifies this as a leaf, not as broken") { ingested =>
    val (harness, summary) = (ingested.harness, ingested.summary)
    harness
      .one(sql"SELECT sentinel_ratio FROM snapshot".query(float8.opt))
      .map(ratio => expect.all(summary.sentinelRatio == 1.0, ratio == Some(1.0)))
  }

  test("the snapshot ends up ready, and that is the only state reads accept") { ingested =>
    val harness = ingested.harness
    harness
      .one(
        sql"SELECT status, indexed_at IS NOT NULL FROM snapshot"
          .query(Codecs.snapshotStatus *: bool)
      )
      .map { (status, indexed) =>
        expect.all(status == SnapshotStatus.Ready, indexed)
      }
  }

  test("symbol rows carry the keys the symbol layer derives") { ingested =>
    val harness = ingested.harness
    // The join between modules: what ingest stored has to be exactly what `SymbolKeys.of`
    // produces for that symbol and that repository, or no cross-repo lookup will ever
    // match (spec §2).
    val text   = "scip-java maven jdk 21 java/lang/String#"
    val parsed = ScipSymbol.parse(text) match {
      case Right(global: ScipSymbol.Global) => global
      case other                            => unexpected(s"unparsed: $other")
    }
    for {
      repo <- harness.one(sql"SELECT id FROM repo".query(Codecs.repoId))
      row  <- harness.one(
               sql"""SELECT symbol_hash, symbol_key, is_sentinel_package FROM symbol
                       WHERE symbol_text = 'scip-java maven jdk 21 java/lang/String#'"""
                 .query(Codecs.digest128 *: Codecs.digest128 *: bool)
             )
    } yield {
      val (hash, key, sentinel) = row
      val expected              = SymbolKeys.of(parsed, RepoId(repo))
      expect.all(
        hash == (expected.hash: Digest128),
        key == (expected.key: Digest128),
        !sentinel
      )
    }
  }

  test("a symbol nothing here defines is named from its own string") { ingested =>
    // `java/lang/String#` is the JDK's: no document describes it, and this name is the only
    // thing `searchSymbols` can find it by.
    ingested.harness
      .one(
        sql"""SELECT display_name, kind_num FROM symbol
               WHERE symbol_text = 'scip-java maven jdk 21 java/lang/String#'"""
          .query(text.opt *: int4.opt)
      )
      .map(expect.same((Some("String"), None), _))
  }

  test("a name read off the string never replaces the one the indexer gave") { ingested =>
    // Every document that references a symbol interns it with no metadata, in an order
    // nobody controls, and the document that defines it has to win whichever comes first.
    val indexed: Map[String, String] =
      index.documents
        .flatMap(_.symbols.flatMap(info => info.displayName.map(info.symbol -> _)))
        .filter((symbol, _) => isGlobal(symbol))
        .toMap
    val differing = indexed.filter { (symbol, name) =>
      ScipSymbol.parse(symbol) match {
        case Right(global: ScipSymbol.Global) => !global.fallbackDisplayName.contains(name)
        case _                                => false
      }
    }
    ingested.harness
      .query(sql"SELECT symbol_text, display_name FROM symbol".query(text *: text.opt))
      .map { rows =>
        val stored = rows.toMap
        expect.all(
          // Without a symbol whose two names differ this would pass for the wrong reason.
          differing.nonEmpty,
          indexed.forall((symbol, name) => stored.get(symbol).flatten.contains(name)),
          stored.values.forall(_.isDefined)
        )
      }
  }

  test("ranges the reader dropped are a warning and rows, not a failure") {
    // ADR 0031: the reader dropped what it could not read as text (notes §6). Ingest must
    // still take the document, sum the loss up in one warning, and keep every range as
    // the wire had it.
    val target  = index.documents.head.relativePath
    val dropped =
      (0 until 6).toVector.map { i =>
        RejectedRange(i, s"local $i", ScipRange(3, 9 + i, 3, 4), enclosing = false)
      } :+ RejectedRange(9, "scip-java maven . . Foo#", ScipRange(12, 0, 4, 1), enclosing = true)
    val documents =
      index.documents.map(d => if d.relativePath == target then d.copy(rejected = dropped) else d)
    val rows = sql"""SELECT r.occurrence_index, r.symbol_text, r.enclosing,
                            r.start_line, r.start_character, r.end_line, r.end_character
                       FROM rejected_range r
                       JOIN document d ON d.id = r.document_id AND d.snapshot_id = r.snapshot_id
                      WHERE d.relative_path = $text
                      ORDER BY r.occurrence_index"""
      .query(int4 *: text *: bool *: int4 *: int4 *: int4 *: int4)
      .map { case (at, symbol, enclosing, sl, sc, el, ec) =>
        RejectedRange(at, symbol, ScipRange(sl, sc, el, ec), enclosing)
      }
    for {
      harness  <- IngestHarness.create("ingest_rejected_range")
      summary  <- harness.ingest(IngestHarness.request(name = "rejected"), documents)
      status   <- harness.one(sql"SELECT status FROM snapshot".query(Codecs.snapshotStatus))
      docs     <- harness.count("document")
      warnings <- harness.query(sql"SELECT kind, detail FROM snapshot_warning".query(text *: text))
      stored   <- Sessions.single(harness.database.config).use(_.execute(rows)(target))
      total    <- harness.count("rejected_range")
    } yield expect.all(
      summary.warnings == 1,
      status == SnapshotStatus.Ready,
      docs == index.documents.size.toLong,
      warnings.map(_._1) == List("malformed_range"),
      warnings.head._2.startsWith(s"$target: 7 range(s) describe no text"),
      warnings.head._2.contains("`local 0` at 3:9-3:4 (occurrence dropped)"),
      warnings.head._2.endsWith("; and 2 more"),
      stored == dropped.toList,
      total == 7L
    )
  }

  test("a document with no text anywhere is a warning, not a failure") {
    // ADR 0014: the CLI could not find the file, or the upload bypassed it, and everything
    // except the file's text still works — so the snapshot must still go ready. Its own
    // database, because it is a case that changes what ingest writes.
    val missing   = index.documents.head.relativePath
    val documents =
      index.documents.map(d => if d.relativePath == missing then d.copy(text = None) else d)
    for {
      harness  <- IngestHarness.create("ingest_dirty")
      summary  <- harness.ingest(IngestHarness.request(name = "dirty"), documents)
      status   <- harness.one(sql"SELECT status FROM snapshot".query(Codecs.snapshotStatus))
      warnings <- harness.query(sql"SELECT kind, detail FROM snapshot_warning".query(text *: text))
      noSha    <- harness.count("document WHERE git_blob_sha IS NULL")
      noSource <- harness.count("document WHERE source_uri IS NULL")
    } yield expect.all(
      summary.warnings == 1,
      summary.sources == 25,
      status == SnapshotStatus.Ready,
      warnings.map(_._1) == List("missing_source_text"),
      warnings.head._2.contains(missing),
      noSha == 1L,
      noSource == 1L
    )
  }

  test("scip-go's index of a module without a version goes ready, in UTF-16, providing nothing") {
    // Indexed outside git, scip-go writes `example.com/unicode .`: a package name and no
    // version. That used to fail the whole ingest on `package`'s CHECK (version <> '.').
    val go                         = Fixtures.goUnicodeFilled
    val lines                      = Fixtures.goUnicodeSource.split("\n", -1)
    val names: Map[String, String] =
      go.documents.head.occurrences.flatMap { o =>
        ScipSymbol
          .parse(o.symbol)
          .toOption
          .collect { case g: ScipSymbol.Global => g }
          .flatMap(g => g.descriptorList.toOption.flatMap(_.lastOption).map(d => g.text -> d.name))
      }.toMap
    for {
      harness <- IngestHarness.create("ingest_go")
      summary <- harness.ingest(
                   IngestHarness.request(name = "go-unicode", metadata = go.metadata),
                   go.documents
                 )
      status   <- harness.one(sql"SELECT status FROM snapshot".query(Codecs.snapshotStatus))
      packages <- harness.count("package")
      repoId   <- harness.one(sql"SELECT id FROM repo".query(Codecs.repoId))
      defined  <- harness.query(
                   sql"""SELECT sym.symbol_text, sym.symbol_hash, sym.is_sentinel_package,
                                 d.sl, d.sc, d.ec
                            FROM definition d JOIN symbol sym ON sym.id = d.symbol_id"""
                     .query(text *: Codecs.digest128 *: bool *: int4 *: int4 *: int4)
                 )
    } yield {
      val named = defined.collect {
        case (symbol, _, _, sl, sc, ec) if !names(symbol).contains("/") =>
          names(symbol) -> lines(sl).substring(sc, ec)
      }
      val scoped = defined.forall { case (symbol, hash, sentinel, _, _, _) =>
        ScipSymbol
          .parse(symbol)
          .toOption
          .collect { case g: ScipSymbol.Global => g }
          .exists(g =>
            !sentinel && hash == (SymbolKeys.symbolHash(g, repoId): Digest128) &&
              hash != (SymbolKeys.symbolHash(g, RepoId(repoId.value + 1)): Digest128)
          )
      }
      expect.all(
        summary.warnings == 0,
        status == SnapshotStatus.Ready,
        packages == 0L,
        named.sizeIs >= 4,
        named.exists((name, _) => name.exists(_ > 0x7f)),
        named.forall((name, covered) => name == covered),
        scoped
      )
    }
  }

  test("an external symbol's relationship is the snapshot's, and its symbol is only named") {
    // ADR 0045: scip-go records that the standard library's `bytes.Buffer` implements the
    // module's `Writer`. Only that edge is read: the buffer's symbol row gets the name its
    // own string gives, nothing the index said about it.
    val go     = Fixtures.goWritersFilled
    val buffer = "scip-go gomod github.com/golang/go/src go1.22 bytes/Buffer#"
    val writer = "scip-go gomod example.com/writers v0.1.0 `example.com/writers`/Writer#"
    val count  = "scip-go gomod example.com/writers v0.1.0 `example.com/writers`/Count#"
    for {
      harness <- IngestHarness.create("ingest_external")
      summary <- harness.ingest(
                   IngestHarness.request(name = "go-writers", metadata = go.metadata),
                   go.documents,
                   go.externalSymbols
                 )
      edges <- harness.query(
                 sql"""SELECT f.symbol_text, t.symbol_text, r.flags::int4
                           FROM symbol_relationship r
                           JOIN symbol f ON f.id = r.from_symbol_id
                           JOIN symbol t ON t.id = r.to_symbol_id"""
                   .query(text *: text *: int4)
               )
      named <- harness.query(
                 sql"""SELECT display_name, kind_num FROM symbol
                          WHERE symbol_text = 'scip-go gomod github.com/golang/go/src go1.22 bytes/Buffer#'"""
                   .query(text.opt *: int4.opt)
               )
      defined <-
        harness.count(
          "definition d JOIN symbol s ON s.id = d.symbol_id WHERE s.symbol_text LIKE '%bytes/Buffer#'"
        )
    } yield expect.all(
      summary.warnings == 0,
      edges.contains((buffer, writer, 2)),
      // The module's own implementation still comes from its document.
      edges.contains((count, writer, 2)),
      named == List((Some("Buffer"), None)),
      defined == 0L
    )
  }

  test(
    "a release snapshot writes what a branch head does, except the packages it consumes"
  ) {
    for {
      harness <- IngestHarness.create("ingest_release")
      summary <- harness.ingest(
                   IngestHarness.request(
                     name = "release-lib",
                     kind = SnapshotKind.Release,
                     ref = "refs/tags/v1.0.0"
                   ),
                   index.documents
                 )
      definitions <- harness.count("definition")
      postings    <- harness.count("symbol_document")
      consumed    <- harness.count("package_consumed_by")
      withBlob    <- harness.count("document WHERE occurrence_blob_uri IS NOT NULL")
      withSource  <- harness.count("document WHERE source_uri IS NOT NULL")
      keys        <- harness.objects.keys
    } yield expect.all(
      summary.definitions == globalDefinitions,
      // ADR 0038: an exact jump lands in a release, and navigation goes on from there.
      summary.postings == distinctPostings,
      summary.blobs == 26,
      summary.sources == 26,
      definitions == globalDefinitions.toLong,
      postings == distinctPostings.toLong,
      // The one thing left out: what it consumes would otherwise be pinned by it for good,
      // and wait to be indexed in its turn (ADR 0037).
      consumed == 0L,
      withBlob == 26L,
      withSource == 26L,
      keys.size == 52
    )
  }

  // ADR 0033: a repository's texts are stored once per content.

  test("a text the repository already has is not stored again, and its documents share it") {
    val readme = ScipDocument(
      relativePath = "README.md",
      language = None,
      occurrences = Vector.empty,
      symbols = Vector.empty,
      text = Some("# common\n")
    )
    val documents = index.documents :+ readme
    val distinct  = documents.flatMap(_.text).map(SourceText.factsOf(_).gitBlobSha).distinct
    for {
      harness <- IngestHarness.create("ingest_source_dedup")
      first   <- harness.ingest(IngestHarness.request(commitSha = "1" * 40), documents)
      keysOne <- harness.objects.keys
      second  <- harness.ingest(
                  IngestHarness.request(commitSha = "2" * 40, ref = "refs/heads/feature"),
                  documents
                )
      other <-
        harness.ingest(IngestHarness.request(name = "other", commitSha = "3" * 40), Vector(readme))
      keysAll <- harness.objects.keys
      rows    <- harness.count("source_text")
      stored  <- harness.count("source_text WHERE stored")
      // Pairs of the two snapshots' same-path documents naming different texts.
      differ <- harness.count(
                  """document a JOIN document b ON a.relative_path = b.relative_path
                     WHERE a.snapshot_id < b.snapshot_id
                       AND a.source_text_id IS DISTINCT FROM b.source_text_id
                       AND a.snapshot_id IN (SELECT s.id FROM snapshot s JOIN repo r ON r.id = s.repo_id
                                              WHERE r.ghe_name = 'common')
                       AND b.snapshot_id IN (SELECT s.id FROM snapshot s JOIN repo r ON r.id = s.repo_id
                                              WHERE r.ghe_name = 'common')"""
                )
      readmeRow <- harness.one(
                     sql"""SELECT occurrence_blob_uri, source_uri FROM document
                           WHERE relative_path = 'README.md'
                             AND snapshot_id = #${first.snapshotId.value.toString}"""
                       .query(text.opt *: text.opt)
                   )
    } yield {
      val texts = keysAll.filter(_.startsWith(ObjectKeys.Repos))
      expect.all(
        first.sources == documents.size,
        second.sources == documents.size,
        other.sources == 1,
        keysOne.count(_.startsWith(ObjectKeys.Repos)) == distinct.size,
        // The second snapshot wrote no text; another repository writes its own copy.
        texts.size == distinct.size + 1,
        rows == distinct.size.toLong + 1,
        stored == rows,
        differ == 0L,
        // A file with no occurrences has no blob, but has its text.
        readmeRow._1.isEmpty,
        readmeRow._2.exists(uri => texts.exists(uri.endsWith))
      )
    }
  }

  test("a snapshot records its build's dependency list, and whether it had one (ADR 0036)") {
    val log4j                                                                               = ResolvedDependency("maven/org.apache.logging.log4j/log4j-core", "2.14.1")
    val jackson                                                                             = ResolvedDependency("maven/com.fasterxml.jackson.core/jackson-databind", "2.15.2")
    def listed(harness: IngestHarness): IO[List[(String, Boolean, String, String, String)]] =
      harness.query(
        sql"""SELECT s.ref, s.has_dependency_list, p.name, p.version, sd.scope
                FROM snapshot s
                LEFT JOIN snapshot_dependency sd ON sd.snapshot_id = s.id
                LEFT JOIN package p ON p.id = sd.package_id
               ORDER BY s.ref, p.name"""
          .query(text *: bool *: text.opt *: text.opt *: text.opt)
          .map { case (ref, has, name, version, scope) =>
            (ref, has, name.getOrElse(""), version.getOrElse(""), scope.getOrElse("-"))
          }
      )
    for {
      harness <- IngestHarness.create("ingest_dependencies")
      // Listed twice: a package two projects of one build both resolve, one only in its
      // tests; the build ships it. jackson's build tool gave no scope.
      _ <- harness.ingest(
             IngestHarness
               .request(name = "deps", ref = "refs/heads/a")
               .copy(dependencies =
                 Some(
                   Vector(
                     log4j.copy(scope = Some(DependencyScope.Test)),
                     jackson,
                     log4j.copy(scope = Some(DependencyScope.Runtime))
                   )
                 )
               ),
             index.documents.take(1)
           )
      _ <- harness.ingest(
             IngestHarness
               .request(name = "deps", ref = "refs/heads/b", commitSha = "b" * 40)
               .copy(dependencies = Some(Vector.empty)),
             index.documents.take(1)
           )
      _ <- harness.ingest(
             IngestHarness.request(name = "deps", ref = "refs/heads/c", commitSha = "c" * 40),
             index.documents.take(1)
           )
      rows <- listed(harness)
    } yield expect.same(
      List(
        ("refs/heads/a", true, jackson.name, jackson.version, "-"),
        ("refs/heads/a", true, log4j.name, log4j.version, "runtime"),
        // An empty list is a build that resolved nothing; no list is not knowing.
        ("refs/heads/b", true, "", "", "-"),
        ("refs/heads/c", false, "", "", "-")
      ),
      rows
    )
  }

  test("a build's dependency list is not what its code consumes") {
    // `package_consumed_by` feeds release GC and the onboarding queue; the list must not.
    for {
      harness <- IngestHarness.create("ingest_dependencies_apart")
      _       <- harness.ingest(
             IngestHarness
               .request(name = "apart")
               .copy(dependencies =
                 Some(Vector(ResolvedDependency("maven/org.example/only-listed", "1.0")))
               ),
             index.documents.take(1)
           )
      consumed <- harness.count(
                    "package_consumed_by pc JOIN package p ON p.id = pc.package_id " +
                      "WHERE p.name = 'maven/org.example/only-listed'"
                  )
      listed <- harness.count("snapshot_dependency")
    } yield expect.all(consumed == 0L, listed == 1L)
  }
  // ADR 0026: what a snapshot was uploaded from decides what may replace it.

  private type SnapshotRowOf = (Long, String, String, String, Boolean)

  /** Every snapshot: `(id, ref, kind, status, from_protected_ref)`, oldest first. */
  private def snapshotRows(harness: IngestHarness): IO[List[SnapshotRowOf]] =
    harness.query(
      sql"SELECT id, ref, kind, status, from_protected_ref FROM snapshot ORDER BY id"
        .query(int8 *: text *: text *: text *: bool)
    )

  /** The snapshot row alone, as an ingest that has started and written nothing yet. */
  private def place(harness: IngestHarness, request: SnapshotRequest): IO[SnapshotPlacement] =
    Sessions.single(harness.database.config).use { session =>
      val writer = SnapshotWriter.sql(session, harness.objects)
      writer.upsertRepo(request.repo).flatMap(writer.replaceSnapshot(_, request))
    }

  private def fail(harness: IngestHarness, snapshot: SnapshotId): IO[Unit] =
    Sessions
      .single(harness.database.config)
      .use(SnapshotWriter.sql(_, harness.objects).markFailed(snapshot, "boom"))

  private val fromMain: SnapshotRequest =
    IngestHarness.request(name = "guarded").copy(fromProtectedRef = true)

  private val fromBranch: SnapshotRequest =
    IngestHarness.request(name = "guarded", ref = "refs/heads/evil")

  test("a snapshot from a protected ref is kept when an upload not from one names its commit") {
    for {
      harness   <- IngestHarness.create("ingest_kept")
      first     <- harness.ingest(fromMain, index.documents)
      second    <- harness.ingest(fromBranch, index.documents.take(1))
      rows      <- snapshotRows(harness)
      documents <- harness.count("document")
    } yield expect.all(
      !first.kept,
      second.kept,
      second.snapshotId == first.snapshotId,
      second.documents == 0,
      rows == List((first.snapshotId.value, "refs/heads/main", "branch_head", "ready", true)),
      // Nothing of the second upload was written, and nothing of the first was lost.
      documents == 26L
    )
  }

  test("a protected release is not demoted by a branch_head upload of its commit") {
    val tag     = "refs/tags/v1.0.0"
    val release =
      IngestHarness
        .request(name = "guarded", kind = SnapshotKind.Release, ref = tag)
        .copy(fromProtectedRef = true)
    for {
      harness <- IngestHarness.create("ingest_kept_release")
      first   <- harness.ingest(release, index.documents)
      second  <- harness.ingest(fromBranch, index.documents)
      rows    <- snapshotRows(harness)
    } yield expect.all(
      second.kept,
      rows == List((first.snapshotId.value, tag, "release", "ready", true))
    )
  }

  test("an ingest in flight from a protected ref is not replaced either") {
    for {
      harness <- IngestHarness.create("ingest_kept_in_flight")
      started <- place(harness, fromMain)
      second  <- harness.ingest(fromBranch, index.documents)
      rows    <- snapshotRows(harness)
    } yield expect.all(
      started == SnapshotPlacement.Created(started.id),
      second.kept,
      second.snapshotId == started.id,
      rows == List((started.id.value, "refs/heads/main", "branch_head", "ingesting", true))
    )
  }

  test("a failed protected snapshot is replaced by any upload, and a ready one by a protected one") {
    for {
      harness <- IngestHarness.create("ingest_replaced")
      started <- place(harness, fromMain)
      _       <- fail(harness, started.id)
      // The protected upload's ingest failed: its commit has no answer to protect.
      branch      <- harness.ingest(fromBranch, index.documents)
      afterBranch <- snapshotRows(harness)
      // Uploads GHE does not vouch for replace one another, as they always did.
      again      <- harness.ingest(fromBranch, index.documents)
      afterAgain <- snapshotRows(harness)
      // A protected upload replaces that, and another protected upload replaces it in turn.
      main      <- harness.ingest(fromMain, index.documents)
      afterMain <- snapshotRows(harness)
      tagged    <- harness.ingest(fromMain.copy(ref = "refs/tags/v1.0.0"), index.documents)
      afterTag  <- snapshotRows(harness)
    } yield expect.all(
      !branch.kept && !again.kept && !main.kept && !tagged.kept,
      afterBranch == List(
        (branch.snapshotId.value, "refs/heads/evil", "branch_head", "ready", false)
      ),
      afterAgain == List(
        (again.snapshotId.value, "refs/heads/evil", "branch_head", "ready", false)
      ),
      again.snapshotId != branch.snapshotId,
      afterMain == List((main.snapshotId.value, "refs/heads/main", "branch_head", "ready", true)),
      afterTag == List((tagged.snapshotId.value, "refs/tags/v1.0.0", "branch_head", "ready", true))
    )
  }

  test("a tag's upload takes the commit main indexed, protected tag or not") {
    val tag = "refs/tags/v1.0.0"
    for {
      harness <- IngestHarness.create("ingest_tag_release")
      _       <- harness.ingest(fromMain, index.documents)
      // The release of the commit `main` is at. Nobody protected the tag.
      release <- harness.ingest(
                   IngestHarness.request(name = "guarded", kind = SnapshotKind.Release, ref = tag),
                   index.documents
                 )
      rows <- snapshotRows(harness)
    } yield expect.all(
      !release.kept,
      rows == List((release.snapshotId.value, tag, "release", "ready", false))
    )
  }

  private val pull = "refs/pull/7/merge"

  private val fromPullRequest: SnapshotRequest =
    IngestHarness.request(name = "guarded", ref = pull)

  test("a pull request's upload replaces nothing another ref uploaded, protected or not") {
    for {
      harness <- IngestHarness.create("ingest_pull_kept")
      // No protection anywhere: a branch's own push job indexed the commit.
      branch <- harness.ingest(fromBranch, index.documents)
      second <- harness.ingest(fromPullRequest, index.documents.take(1))
      rows   <- snapshotRows(harness)
    } yield expect.all(
      second.kept,
      second.snapshotId == branch.snapshotId,
      rows == List((branch.snapshotId.value, "refs/heads/evil", "branch_head", "ready", false))
    )
  }

  test("a pull request's upload indexes a new commit, and replaces its own pull request's") {
    for {
      harness <- IngestHarness.create("ingest_pull_own")
      first   <- harness.ingest(fromPullRequest, index.documents)
      again   <- harness.ingest(fromPullRequest, index.documents)
      // Another pull request at the same commit is another ref.
      other     <- harness.ingest(fromPullRequest.copy(ref = "refs/pull/8/merge"), index.documents)
      afterPull <- snapshotRows(harness)
      // The branch's own job, whose commit GHE does vouch for, replaces the pull request's.
      branch      <- harness.ingest(fromBranch, index.documents)
      afterBranch <- snapshotRows(harness)
    } yield expect.all(
      !first.kept && !again.kept,
      again.snapshotId != first.snapshotId,
      other.kept,
      afterPull == List((again.snapshotId.value, pull, "branch_head", "ready", false)),
      !branch.kept,
      afterBranch == List(
        (branch.snapshotId.value, "refs/heads/evil", "branch_head", "ready", false)
      )
    )
  }

  test(
    "source_text_search is populated for branch_head only, backfills after a release, and skips NUL-containing texts"
  ) {
    def textDoc(path: String, body: String): ScipDocument =
      ScipDocument(
        relativePath = path,
        language = None,
        text = Some(body),
        occurrences = Vector.empty,
        symbols = Vector.empty
      )

    val normal = textDoc("application.conf", "kafka.topic = \"orders.created\"\n")
    val nulDoc = textDoc("weird.dat", "hello\u0000world\n")

    for {
      harness <- IngestHarness.create("ingest_search_text")
      // A release stores source_text in S3 but leaves source_text_search empty.
      _ <- harness.ingest(
             IngestHarness.request(
               kind = SnapshotKind.Release,
               commitSha = "1" * 40,
               ref = "refs/tags/v1.0.0"
             ),
             Vector(normal)
           )
      searchAfterRelease <- harness.count("source_text_search")
      sourceAfterRelease <- harness.count("source_text")
      keysAfterRelease   <- harness.objects.keys
      // A branch_head sharing the same content reuses the S3 object and backfills search.
      _ <- harness.ingest(
             IngestHarness.request(commitSha = "2" * 40, ref = "refs/heads/main"),
             Vector(normal, nulDoc)
           )
      searchAfterBranch <- harness.count("source_text_search")
      sourceAfterBranch <- harness.count("source_text")
      keysAfterBranch   <- harness.objects.keys
    } yield expect.all(
      sourceAfterRelease == 1L,
      searchAfterRelease == 0L,
      keysAfterRelease.size == 1,
      sourceAfterBranch == 2L,
      // Only `normal` is indexed; `nulDoc` is stored in S3/source_text but skipped from search.
      searchAfterBranch == 1L,
      // `normal` was NOT uploaded a second time; only `nulDoc` added a new S3 object.
      keysAfterBranch.size == 2
    )
  }
}
