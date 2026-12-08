package horizon.api

import java.time.Instant

import caliban.GraphQLRequest
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.circe.{Decoder, Json}
import zio.{ZEnvironment, ZIO}

import horizon.auth.{AuthenticatedSession, UserId}

import CrossRepoFixture.*
import CrossRepoIngest.{Ingested, JobSnapshot, graphql, runZio}

/** Spec §8 items 1 and 2, end to end: real `index.scip` bytes for four repositories go
  * through the CI control plane (`createIndexUpload` → PUT to the presigned key →
  * `finalizeIndexUpload`), the ingest worker turns each queued job into a snapshot, and
  * then every claim below is checked over GraphQL as a human viewer would see it:
  *
  *   1. a consumer pinned to an indexed release resolves **exactly** into it, and the
  *      symbol string it recorded is byte-identical to the one the library defined;
  *   2. a leaf pinned to a version nobody indexed still navigates, but **approximately** —
  *      and says so;
  *   3. `Symbol.references` aggregates callers across repositories *and* versions, from
  *      tier-1 postings (`groups`) and tier-2 blobs (`nodes`) alike;
  *   4. two leaves that emit byte-identical `. .` sentinel symbols never resolve, list
  *      definitions, or count references into each other.
  *
  * Nothing is seeded with SQL. `NavigationApiSuite` covers each resolver against
  * hand-placed rows; what this suite adds is that the rows the *write path* produces are
  * the rows those resolvers expect — the join only works if ingest's `symbol_hash` /
  * `symbol_key` and the read side's agree, which neither half's own tests can show.
  */
object CrossRepoEndToEndSuite extends weaver.IOSuite {

  override type Res = Ingested

  override def sharedResource: Resource[IO, Ingested] =
    CrossRepoIngest.resource("api_cross_repo_e2e")

  private val human = ViewerContext(
    RequestIdentity.Human(AuthenticatedSession(UserId(1L), "octocat", "token", Nil, Instant.MAX)),
    RepoAccess.signedIn(Set.empty)
  )

  // ---- response shapes ----

  private final case class Package(name: String, version: String) derives Decoder
  private final case class Group(repoName: String, path: String, count: Int) derives Decoder
  private final case class References(totalCount: Int, groups: List[Group], nodes: List[Loc])
      derives Decoder
  private final case class SymbolView(
      text: String,
      resolution: Option[String],
      definitions: List[Loc]
  ) derives Decoder
  private final case class OccurrenceView(range: Span, symbol: SymbolView) derives Decoder

  private val LocFields: String =
    "repoOwner repoName path commitSha ref range { startLine startCharacter endLine endCharacter }"
  private val OccurrenceFields: String =
    s"range { startLine startCharacter endLine endCharacter } symbol { text resolution definitions { $LocFields } }"
  private val ReferenceFields: String =
    s"totalCount groups { repoName path count } nodes { $LocFields }"

  /** A navigation query as the human viewer, against the shared ingest. */
  private def navigate[A: Decoder](ingested: Ingested, query: String, path: String*): IO[A] =
    ingested.harness.withEnv(env => graphql[A](env, human, query, path*))

  private def documentQuery(repo: RepoFixture, file: SourceFile, fields: String): String =
    s"""{
       |  repository(owner: "$Org", name: "${repo.name}") {
       |    snapshot { document(path: "${file.path}") { $fields } }
       |  }
       |}""".stripMargin

  private val DocumentPath: Seq[String] = Seq("repository", "snapshot", "document")

  private def at(file: SourceFile, mention: Mention): String =
    s"line: ${mention.line}, character: ${file.span(mention).startCharacter}"

  /** The occurrence on `mention`'s line whose range is `mention`'s — several share a line. */
  private def occurrenceAt(
      occurrences: List[OccurrenceView],
      file: SourceFile,
      mention: Mention
  ): Option[OccurrenceView] =
    occurrences.find(_.range == file.span(mention))

  // ---- tests ----

  pureTest("every fixture mention names the token actually at its range") {
    val mismatches =
      for {
        repo    <- repos
        file    <- repo.files
        mention <- file.mentions
        if !file.textAt(mention).contains(mention.token)
      } yield s"${repo.name}/${file.path}:${mention.line} '${mention.token}'"
    expect.same(Nil, mismatches)
  }

  test("all four uploads land READY through the GraphQL control plane and the worker") { ingested =>
    val perRepo = ingested.jobs.map { (repo, job) =>
      expect.same("READY", job.status) and
        expect.same(repo.files.size, job.documentsIngested) and
        expect.same(Some(JobSnapshot(repo.commitSha)), job.snapshot)
    }
    IO.pure(expect.same(repos.size, ingested.claimed) and perRepo.combineAll)
  }

  test("the upload token that made an upload reads its job's progress, never its snapshot") {
    ingested =>
      val perRepo = ingested.jobsAsUploader.map { (repo, job) =>
        expect.same("READY", job.status) and
          expect.same(repo.files.size, job.documentsIngested) and
          expect.same(None, job.snapshot)
      }
      IO.pure(expect.same(repos.size, ingested.jobsAsUploader.size) and perRepo.combineAll)
  }

  test("a consumer pinned to an indexed release resolves EXACTLY into that release") { ingested =>
    val query =
      documentQuery(
        consumer,
        appJava,
        s"""importDef: definition(${at(appJava, consumerImport)}) { $LocFields }
             |callDef: definition(${at(appJava, consumerGreet1)}) { $LocFields }
             |call: occurrences(startLine: ${consumerGreet1.line}, endLine: ${consumerGreet1.line}) { $OccurrenceFields }""".stripMargin
      )
    final case class Doc(importDef: List[Loc], callDef: List[Loc], call: List[OccurrenceView])
        derives Decoder
    final case class Snap(provides: List[Package], consumes: List[Package]) derives Decoder

    val packages =
      s"""{
           |  lib: repository(owner: "$Org", name: "mylib") {
           |    snapshot(revision: "v1.2.3") { provides { name version } consumes { name version } }
           |  }
           |  app: repository(owner: "$Org", name: "consumer") {
           |    snapshot { provides { name version } consumes { name version } }
           |  }
           |}""".stripMargin

    val libGreet = mylib.location(greeterJava, greetMethod)
    for {
      doc <- navigate[Doc](ingested, query, DocumentPath*)
      lib <- navigate[Snap](ingested, packages, "lib", "snapshot")
      app <- navigate[Snap](ingested, packages, "app", "snapshot")
    } yield {
      val call         = occurrenceAt(doc.call, appJava, consumerGreet1)
      val mylibPackage = Package("maven/com.acme/mylib", "1.2.3")
      // Into the release snapshot: its tag, its commit, the defining token's own range.
      expect.same(List(mylib.location(greeterJava, greeterClass)), doc.importDef) and
        expect.same(List(libGreet), doc.callDef) and
        // §8.1's premise, observed rather than assumed: the string the consumer's index
        // recorded at the call site is byte-for-byte the string the library defined.
        expect.same(Some(LibGreet), call.map(_.symbol.text)) and
        expect.same(Some(Some("EXACT")), call.map(_.symbol.resolution)) and
        expect.same(Some(List(libGreet)), call.map(_.symbol.definitions)) and
        // The package link both halves recorded: the release provides exactly what the
        // consumer consumes. A release records no consumption of its own (spec §3).
        expect.same(List(mylibPackage), lib.provides) and
        expect.same(Nil, lib.consumes) and
        expect(app.consumes.contains(mylibPackage)) and
        expect.same(Nil, app.provides)
    }
  }

  test("a leaf pinned to an unindexed version falls back to the release, marked APPROXIMATE") {
    ingested =>
      val query =
        documentQuery(
          billing,
          billingMain,
          s"""greetDef: definition(${at(billingMain, billingOldGreet)}) { $LocFields }
             |greet: occurrences(startLine: ${billingOldGreet.line}, endLine: ${billingOldGreet.line}) { $OccurrenceFields }""".stripMargin
        )
      final case class Doc(greetDef: List[Loc], greet: List[OccurrenceView]) derives Decoder

      val libGreet = mylib.location(greeterJava, greetMethod)
      navigate[Doc](ingested, query, DocumentPath*).map { doc =>
        val greet = occurrenceAt(doc.greet, billingMain, billingOldGreet)
        // Lands on 1.2.3's definition — the only version anyone indexed …
        expect.same(List(libGreet), doc.greetDef) and
          // … while the symbol itself is still the 1.1.0 the leaf compiled against, and the
          // API says the answer is a version-stripped guess rather than passing it off as
          // exact (spec §2 step 4, §7 overload renumbering).
          expect.same(Some(OldGreet), greet.map(_.symbol.text)) and
          expect.same(Some(Some("APPROXIMATE")), greet.map(_.symbol.resolution)) and
          // `definitions` shows every version providing the API, so the approximate pick
          // hides nothing that was available.
          expect.same(Some(List(libGreet)), greet.map(_.symbol.definitions))
      }
  }

  test("references aggregate callers across repositories and versions, in both storage tiers") {
    ingested =>
      val bySymbol =
        s"""{ symbol(text: "$LibGreet") {
           |    resolution
           |    definition { $LocFields }
           |    references(first: 10, scope: GLOBAL) { $ReferenceFields }
           |} }""".stripMargin
      final case class Sym(
          resolution: Option[String],
          definition: Option[Loc],
          references: References
      ) derives Decoder

      val byPosition = documentQuery(
        consumer,
        appJava,
        s"refs: references(${at(appJava, consumerGreet1)}, first: 10, scope: GLOBAL) { $ReferenceFields }"
      )
      final case class Doc(refs: References) derives Decoder

      // A repository is counted by its default branch's head (ADR 0027), never by a release
      // of its own, so every caller is a branch head: two calls in the consumer at 1.2.3, one in billing at 1.1.0 — the
      // latter joined in by the version-stripped `symbol_key`.
      val expectedGroups = Set(
        Group("consumer", appJava.path, 2),
        Group("billing", billingMain.path, 1)
      )
      val expectedNodes = Set(
        consumer.location(appJava, consumerGreet1),
        consumer.location(appJava, consumerGreet2),
        billing.location(billingMain, billingOldGreet)
      )

      for {
        sym <- navigate[Sym](ingested, bySymbol, "symbol")
        doc <- navigate[Doc](ingested, byPosition, DocumentPath*)
      } yield expect.same(Some("EXACT"), sym.resolution) and
        expect.same(Some(mylib.location(greeterJava, greetMethod)), sym.definition) and
        expect.same(3, sym.references.totalCount) and
        expect.same(expectedGroups, sym.references.groups.toSet) and
        expect.same(expectedNodes, sym.references.nodes.toSet) and
        expect.same(3, sym.references.nodes.size) and
        // Starting from the call site instead of the bare string reaches the same callers.
        expect.same(sym.references.totalCount, doc.refs.totalCount) and
        expect.same(expectedGroups, doc.refs.groups.toSet) and
        expect.same(expectedNodes, doc.refs.nodes.toSet)
  }

  test("byte-identical `. .` sentinel symbols in two leaves never cross-link") { ingested =>
    def leafQuery(repo: RepoFixture, main: SourceFile, call: Mention): String =
      documentQuery(
        repo,
        main,
        s"""formatDef: definition(${at(main, call)}) { $LocFields }
             |format: occurrences(startLine: ${call.line}, endLine: ${call.line}) { $OccurrenceFields }
             |formatRefs: references(${at(
            main,
            call
          )}, first: 10, scope: GLOBAL) { $ReferenceFields }""".stripMargin
      )
    final case class Doc(formatDef: List[Loc], format: List[OccurrenceView], formatRefs: References)
        derives Decoder
    final case class Bare(symbol: Option[Json]) derives Decoder

    val billingDef  = billing.location(billingUtil, billingUtilFormat)
    val shippingDef = shipping.location(shippingUtil, shippingUtilFormat)

    for {
      b <-
        navigate[Doc](ingested, leafQuery(billing, billingMain, billingFormatCall), DocumentPath*)
      s <- navigate[Doc](
             ingested,
             leafQuery(shipping, shippingMain, shippingFormatCall1),
             DocumentPath*
           )
      bare <- navigate[Bare](ingested, s"""{ symbol(text: "$SentinelFormat") { text } }""")
    } yield {
      val bOcc = occurrenceAt(b.format, billingMain, billingFormatCall)
      val sOcc = occurrenceAt(s.format, shippingMain, shippingFormatCall1)
      // The premise of the test: both leaves really did emit the very same string.
      expect.same(Some(SentinelFormat), bOcc.map(_.symbol.text)) and
        expect.same(Some(SentinelFormat), sOcc.map(_.symbol.text)) and
        // Go-to-definition stays home (step 1, local) …
        expect.same(List(billingDef), b.formatDef) and
        expect.same(List(shippingDef), s.formatDef) and
        expect.same(Some(Some("EXACT")), bOcc.map(_.symbol.resolution)) and
        expect.same(Some(Some("EXACT")), sOcc.map(_.symbol.resolution)) and
        // … `definitions` lists only the leaf's own …
        expect.same(Some(List(billingDef)), bOcc.map(_.symbol.definitions)) and
        expect.same(Some(List(shippingDef)), sOcc.map(_.symbol.definitions)) and
        // … and even a GLOBAL reference search counts only the leaf's own callers.
        expect.same(
          References(
            1,
            List(Group("billing", MainPath, 1)),
            List(billing.location(billingMain, billingFormatCall))
          ),
          b.formatRefs
        ) and
        expect.same(2, s.formatRefs.totalCount) and
        expect.same(List(Group("shipping", MainPath, 2)), s.formatRefs.groups) and
        expect.same(
          Set(
            shipping.location(shippingMain, shippingFormatCall1),
            shipping.location(shippingMain, shippingFormatCall2)
          ),
          s.formatRefs.nodes.toSet
        ) and
        // A bare sentinel string has no repository to be scoped to, so it resolves to
        // nothing rather than to whichever leaf happens to match.
        expect.same(None, bare.symbol)
    }
  }

  // ---- ADR 0010: what the language server asks ----

  test("excludeRepository leaves one repository out of references, counts and groups included") {
    ingested =>
      val query = documentQuery(
        consumer,
        appJava,
        s"""all: references(${at(appJava, consumerGreet1)}, first: 10) { $ReferenceFields }
           |others: references(${at(appJava, consumerGreet1)}, first: 10,
           |  excludeRepository: { owner: "${Org.toUpperCase}", name: "Consumer" }) { $ReferenceFields }""".stripMargin
      )
      final case class Doc(all: References, others: References) derives Decoder
      navigate[Doc](ingested, query, DocumentPath*).map { doc =>
        expect.same(3, doc.all.totalCount) and
          // Matched case-insensitively, like `repository(owner, name)`.
          expect.same(
            References(
              1,
              List(Group("billing", billingMain.path, 1)),
              List(billing.location(billingMain, billingOldGreet))
            ),
            doc.others
          )
      }
  }

  test("nearestSnapshot picks the first listed commit that has a ready snapshot") { ingested =>
    val unknown                              = "0" * 40
    def query(commits: List[String]): String =
      s"""{ repository(owner: "$Org", name: "consumer") {
         |  nearestSnapshot(commits: [${commits.map(c => s"\"$c\"").mkString(", ")}]) { commitSha }
         |} }""".stripMargin
    final case class Repo(nearestSnapshot: Option[JobSnapshot]) derives Decoder
    for {
      found <-
        navigate[Repo](ingested, query(List(unknown, consumer.commitSha.toUpperCase)), "repository")
      missing <- navigate[Repo](ingested, query(List(unknown)), "repository")
      empty   <- navigate[Repo](ingested, query(Nil), "repository")
      // Another repository's commit is not this repository's snapshot.
      foreign <- navigate[Repo](ingested, query(List(billing.commitSha)), "repository")
    } yield expect.same(Some(JobSnapshot(consumer.commitSha)), found.nearestSnapshot) and
      expect.same(None, missing.nearestSnapshot) and
      expect.same(None, empty.nearestSnapshot) and
      expect.same(None, foreign.nearestSnapshot)
  }

  test("every LSP, MCP, browser and admin query is valid against the schema") { ingested =>
    ingested.harness.withEnv { env =>
      runZio(
        GraphQLApi.build(env).flatMap(api => ZIO.fromEither(api.interpreterEither)).flatMap {
          interpreter =>
            ZIO.foreach(
              horizon.queries.LspQueries.all ++ horizon.queries.McpQueries.all ++
                horizon.queries.BrowserQueries.all ++ horizon.queries.AdminQueries.all
            )(q => interpreter.check(q.text).either.map(q.operationName -> _))
        }
      ).map { results =>
        results.map((name, result) => expect(result.isRight, s"$name: $result")).combineAll
      }
    }
  }

  test("the LSP's References query runs by hash, as the editor sends it") { ingested =>
    import caliban.{InputValue, Value}
    val q       = horizon.queries.LspQueries.References
    val request = GraphQLRequest(
      operationName = Some(q.operationName),
      variables = Some(
        Map(
          "owner"     -> Value.StringValue(Org),
          "name"      -> Value.StringValue("consumer"),
          "revision"  -> Value.StringValue(consumer.commitSha),
          "path"      -> Value.StringValue(appJava.path),
          "line"      -> Value.IntValue(consumerGreet1.line),
          "character" -> Value.IntValue(appJava.span(consumerGreet1).startCharacter),
          "first"     -> Value.IntValue(10),
          "exclude"   -> InputValue.ObjectValue(
            Map("owner" -> Value.StringValue(Org), "name" -> Value.StringValue("consumer"))
          )
        )
      ),
      extensions = Some(
        Map(
          "persistedQuery" -> InputValue.ObjectValue(
            Map("version" -> Value.IntValue(1), "sha256Hash" -> Value.StringValue(q.hash))
          )
        )
      )
    )
    ingested.harness.withEnv { env =>
      runZio(
        GraphQLApi
          .build(env, horizon.queries.PersistedQuery.byHash(horizon.queries.LspQueries.all))
          .flatMap { api =>
            ZIO
              .fromEither(api.interpreterEither)
              .flatMap(
                _.provideEnvironment(ZEnvironment(human)).executeRequest(request)
              )
          }
      ).map { response =>
        val text = response.data.toString
        expect(response.errors.isEmpty, response.errors.toString) and
          expect(text.contains("\"totalCount\":1"), text) and
          expect(text.contains(billingMain.path), text)
      }
    }
  }

  test("the browser's Occurrences query runs by hash, as the extension sends it") { ingested =>
    import caliban.{InputValue, Value}
    val q       = horizon.queries.BrowserQueries.Occurrences
    val call    = appJava.span(consumerGreet1)
    val request = GraphQLRequest(
      operationName = Some(q.operationName),
      variables = Some(
        Map(
          "owner"    -> Value.StringValue(Org),
          "name"     -> Value.StringValue("consumer"),
          "revision" -> Value.StringValue(consumer.commitSha),
          "path"     -> Value.StringValue(appJava.path)
        )
      ),
      extensions = Some(
        Map(
          "persistedQuery" -> InputValue.ObjectValue(
            Map("version" -> Value.IntValue(1), "sha256Hash" -> Value.StringValue(q.hash))
          )
        )
      )
    )
    ingested.harness.withEnv { env =>
      runZio(
        GraphQLApi.build(env, Main.PersistedQueries).flatMap { api =>
          ZIO
            .fromEither(api.interpreterEither)
            .flatMap(
              _.provideEnvironment(ZEnvironment(human)).executeRequest(request)
            )
        }
      ).map { response =>
        val text = response.data.toString
        expect(response.errors.isEmpty, response.errors.toString) and
          expect(text.contains(s"\"commitSha\":\"${consumer.commitSha}\""), text) and
          expect(
            text.contains(
              s"\"startLine\":${consumerGreet1.line},\"startCharacter\":${call.startCharacter}"
            ),
            text
          )
      }
    }
  }

  test("the browser's WebDefinition query says where a definition opens on the web") { ingested =>
    import caliban.{InputValue, Value}
    val q     = horizon.queries.BrowserQueries.WebDefinition
    val links = Links.of(
      org.http4s.Uri.unsafeFromString("https://ghe.example.com"),
      org.http4s.Uri.unsafeFromString("https://horizon.example.com/callback")
    )
    val harness =
      ApiHarness(ingested.harness.database, ingested.harness.objects, links = links)
    val request = GraphQLRequest(
      operationName = Some(q.operationName),
      variables = Some(
        Map(
          "owner"     -> Value.StringValue(Org),
          "name"      -> Value.StringValue("consumer"),
          "revision"  -> Value.StringValue(consumer.commitSha),
          "path"      -> Value.StringValue(appJava.path),
          "line"      -> Value.IntValue(consumerGreet1.line),
          "character" -> Value.IntValue(appJava.span(consumerGreet1).startCharacter)
        )
      ),
      extensions = Some(
        Map(
          "persistedQuery" -> InputValue.ObjectValue(
            Map("version" -> Value.IntValue(1), "sha256Hash" -> Value.StringValue(q.hash))
          )
        )
      )
    )
    val lib  = mylib.location(greeterJava, greetMethod)
    val line = lib.range.startLine + 1
    harness.withEnv { env =>
      runZio(
        GraphQLApi.build(env, Main.PersistedQueries).flatMap { api =>
          ZIO
            .fromEither(api.interpreterEither)
            .flatMap(_.provideEnvironment(ZEnvironment(human)).executeRequest(request))
        }
      ).map { response =>
        val text = response.data.toString
        // Into the release the consumer compiled against, at its own commit, on GHE and in
        // Horizon's viewer alike.
        expect(response.errors.isEmpty, response.errors.toString) and
          expect(
            text.contains(
              s"\"hostUrl\":\"https://ghe.example.com/$Org/mylib/blob/${lib.commitSha}/" +
                s"${greeterJava.path}#L$line\""
            ),
            text
          ) and
          expect(
            text.contains(
              s"\"horizonUrl\":\"https://horizon.example.com/view/$Org/mylib/" +
                s"${lib.commitSha}/${greeterJava.path}#L$line\""
            ),
            text
          )
      }
    }
  }

  test("in a release document, a definition's position finds its references") { ingested =>
    val query =
      s"""{
           |  repository(owner: "$Org", name: "mylib") {
           |    snapshot(revision: "v1.2.3") {
           |      document(path: "${greeterJava.path}") {
           |        occurrences { range { startLine } isDefinition symbol { text } }
           |        refs: references(${at(
          greeterJava,
          greetMethod
        )}, first: 10) { $ReferenceFields }
           |        hover(${at(greeterJava, greetMethod)}) { displayName }
           |      }
           |    }
           |  }
           |}""".stripMargin
    final case class Hover(displayName: Option[String]) derives Decoder
    final case class Doc(occurrences: List[Json], refs: References, hover: Option[Hover])
        derives Decoder
    navigate[Doc](ingested, query, DocumentPath*).map { doc =>
      // This file only defines things, so its occurrences are its definitions …
      expect.same(
        List((greeterClass.line, LibGreeter), (greetMethod.line, LibGreet)),
        doc.occurrences.map(o =>
          (
            o.hcursor.downField("range").get[Int]("startLine").toOption.get,
            o.hcursor.downField("symbol").get[String]("text").toOption.get
          )
        )
      ) and
        expect(doc.occurrences.forall(_.hcursor.get[Boolean]("isDefinition").contains(true))) and
        // … and the definition the editor jumped to answers like an occurrence would.
        expect.same(3, doc.refs.totalCount) and
        // … and so does hover, with the definition's name.
        expect.same(Some(Hover(Some("greet"))), doc.hover)
    }
  }
}
