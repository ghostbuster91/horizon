package horizon.api

import java.time.Instant

import scala.concurrent.duration.FiniteDuration

import caliban.{CalibanError, GraphQLRequest}
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import fs2.Stream
import io.circe.parser.parse
import scodec.bits.ByteVector
import weaver.SimpleIOSuite
import zio.{Runtime, Unsafe, ZEnvironment}

import horizon.api.RegexLiterals.LiteralPredicate
import horizon.auth.{AuthenticatedSession, UserId}
import horizon.db.*
import horizon.ingest.{RepoCoordinates, SnapshotIngest, SnapshotRequest}
import horizon.objects.{InMemoryObjectStore, ObjectStore, ObjectUri, PresignedUpload, StoredObject}
import horizon.scip.RepoId
import horizon.scip.index.{ScipDocument, ScipMetadata, ToolInfo as ScipToolInfo}

/** Unit and end-to-end tests for cross-repo text search (`searchText`, ADR 0039). */
object TextSearchSuite extends SimpleIOSuite {

  // -------------------------------------------------------------------------------------
  // Pure unit tests: RegexLiterals
  // -------------------------------------------------------------------------------------

  pureTest("RegexLiterals extracts literals across escapes, groups, flags, and quantifiers") {
    expect.all(
      RegexLiterals.extract("""kafka\.topic\.orders""") ==
        LiteralPredicate.Lit("kafka.topic.orders"),
      RegexLiterals.extract("""^package horizon\.api""") ==
        LiteralPredicate.Lit("package horizon.api"),
      RegexLiterals.extract("""\bfoo_bar\b""") ==
        LiteralPredicate.Lit("foo_bar"),
      RegexLiterals.extract("""(?i)kafka_topic""") ==
        LiteralPredicate.Lit("kafka_topic"),
      RegexLiterals.extract("""(?i:kafka_topic)""") ==
        LiteralPredicate.Lit("kafka_topic"),
      RegexLiterals.extract("""kafka\.topic\.(orders|payments)""") ==
        LiteralPredicate.And(
          List(
            LiteralPredicate.Lit("kafka.topic."),
            LiteralPredicate.Or(
              List(LiteralPredicate.Lit("orders"), LiteralPredicate.Lit("payments"))
            )
          )
        ),
      RegexLiterals.extract("""HORIZON_[A-Z_]+_URL""") ==
        LiteralPredicate.And(
          List(LiteralPredicate.Lit("HORIZON_"), LiteralPredicate.Lit("_URL"))
        ),
      RegexLiterals.extract("""foo+bar""") ==
        LiteralPredicate.And(List(LiteralPredicate.Lit("foo"), LiteralPredicate.Lit("bar"))),
      RegexLiterals.extract("""foo[.]bar""") ==
        LiteralPredicate.Lit("foo.bar"),
      RegexLiterals.extract("""[[:digit:]]+orders""") ==
        LiteralPredicate.Lit("orders"),
      RegexLiterals.extract("""\Qfoo.bar?\E""") ==
        LiteralPredicate.Lit("foo.bar?")
    )
  }

  pureTest("RegexLiterals never over-commits on optional quantifiers or wildcard branches") {
    expect.all(
      // `?` applies to the final `o`, leaving only `fo` (not a 3-char trigram).
      RegexLiterals.extract("foo?") == LiteralPredicate.All,
      RegexLiterals.extract("fooo?") == LiteralPredicate.Lit("foo"),
      RegexLiterals.extract("foo(bar)?") == LiteralPredicate.Lit("foo"),
      RegexLiterals.extract("(foo)?bar") == LiteralPredicate.Lit("bar"),
      // One branch has no indexable literal, so the whole alternation collapses to All.
      RegexLiterals.extract("orders|x") == LiteralPredicate.All,
      RegexLiterals.extract(".*") == LiteralPredicate.All,
      RegexLiterals.extract("""\d{4}-\d{2}""") == LiteralPredicate.All,
      // `\Qfoo\E?` makes the final `o` optional in RE2.
      RegexLiterals.extract("""\Qfoo\E?""") == LiteralPredicate.All
    )
  }

  pureTest("RegexLiterals.hasIndexableTrigram distinguishes selective vs non-selective literals") {
    expect.all(
      RegexLiterals.hasIndexableTrigram("foo"),
      RegexLiterals.hasIndexableTrigram("/v1"),
      RegexLiterals.hasIndexableTrigram("v1/"),
      RegexLiterals.hasIndexableTrigram(".go"),
      !RegexLiterals.hasIndexableTrigram("a.b"),
      !RegexLiterals.hasIndexableTrigram(":::"),
      !RegexLiterals.hasIndexableTrigram("ab")
    )
  }

  // -------------------------------------------------------------------------------------
  // Pure unit tests: TextMatcher
  // -------------------------------------------------------------------------------------

  pureTest("TextMatcher finds literal matches with exact 0-based line/column and strips CR") {
    val body = "first line\r\nsecond Foo and foo line\nthird\n"
    val ci   = TextMatcher.literal("foo", caseSensitive = false).findMatches(body, 10)
    val cs   = TextMatcher.literal("Foo", caseSensitive = true).findMatches(body, 10)
    expect.all(
      !ci.hasMore,
      ci.matches == List(
        TextMatcher.LineMatch(1, 7, "second Foo and foo line"),
        TextMatcher.LineMatch(1, 15, "second Foo and foo line")
      ),
      !cs.hasMore,
      cs.matches == List(
        TextMatcher.LineMatch(1, 7, "second Foo and foo line")
      )
    )
  }

  pureTest("TextMatcher handles RE2 multiline anchors, word boundaries, caps, and long lines") {
    val longLine = ("x" * 200) + "NEEDLE_TOKEN" + ("y" * 200)
    val body     = s"prefix_foo\nfoo bar\n$longLine\n"
    val matcher  = TextMatcher.regex("""^foo\b""", caseSensitive = false).toOption.get
    val found    = matcher.findMatches(body, 10)
    val longHit  = TextMatcher.literal("NEEDLE_TOKEN", caseSensitive = true).findMatches(body, 10)
    val capped   =
      TextMatcher.literal("hit", caseSensitive = true).findMatches("hit hit hit hit", 2)

    expect.all(
      found.matches == List(TextMatcher.LineMatch(1, 0, "foo bar")),
      !found.hasMore,
      longHit.matches.size == 1,
      longHit.matches.head.line == 2,
      longHit.matches.head.column == 200,
      longHit.matches.head.snippet.contains("NEEDLE_TOKEN"),
      longHit.matches.head.snippet.length <= TextMatcher.MaxSnippetLength + 2,
      longHit.matches.head.snippet.startsWith("…"),
      longHit.matches.head.snippet.endsWith("…"),
      capped.matches.size == 2,
      capped.hasMore,
      TextMatcher.regex("[unclosed", caseSensitive = false).isLeft,
      TextMatcher.regex("a" * (TextMatcher.MaxRegexLength + 1), caseSensitive = false).isLeft
    )
  }

  // -------------------------------------------------------------------------------------
  // End-to-end GraphQL + Postgres + S3 tests
  // -------------------------------------------------------------------------------------

  private final class CountingObjectStore(
      delegate: InMemoryObjectStore,
      gets: Ref[IO, Int]
  ) extends ObjectStore[IO] {
    def getCount: IO[Int]                                                                = gets.get
    def resetGetCount: IO[Unit]                                                          = gets.set(0)
    override def uriOf(key: String): ObjectUri                                           = delegate.uriOf(key)
    override def put(key: String, bytes: ByteVector): IO[ObjectUri]                      = delegate.put(key, bytes)
    override def get(uri: ObjectUri): IO[ByteVector]                                     = gets.update(_ + 1) *> delegate.get(uri)
    override def read(uri: ObjectUri): Stream[IO, Byte]                                  = delegate.read(uri)
    override def stat(key: String): IO[Option[StoredObject]]                             = delegate.stat(key)
    override def presignPut(key: String, expiresIn: FiniteDuration): IO[PresignedUpload] =
      delegate.presignPut(key, expiresIn)
    override def deletePrefix(prefix: String): IO[Int] = delegate.deletePrefix(prefix)
    override def delete(keys: List[String]): IO[Int]   = delegate.delete(keys)
  }

  private def runZio[A](task: zio.Task[A]): IO[A] =
    IO.fromFuture(IO(Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))))

  private def textDoc(path: String, body: String): ScipDocument =
    ScipDocument(
      relativePath = path,
      language = None,
      text = Some(body),
      occurrences = Vector.empty,
      symbols = Vector.empty
    )

  private def snapshotRequest(
      org: String,
      name: String,
      commitSha: String,
      ref: String,
      kind: SnapshotKind = SnapshotKind.BranchHead,
      visibility: Visibility = Visibility.Public,
      tool: String = "scip-java"
  ): SnapshotRequest =
    SnapshotRequest(
      repo = RepoCoordinates(org, name, defaultBranch = "main", visibility = visibility),
      commitSha = commitSha,
      ref = ref,
      kind = kind,
      metadata = ScipMetadata(
        projectRoot = s"file:///work/$name",
        tool = ScipToolInfo(tool, "0.10.0")
      )
    )

  private val anonymous                                                         = ViewerContext(RequestIdentity.Anonymous, RepoAccess.publicOnly)
  private def humanViewer(privateRepos: Set[RepoId] = Set.empty): ViewerContext =
    ViewerContext(
      RequestIdentity.Human(
        AuthenticatedSession(UserId(1L), "octocat", "token", Nil, Instant.MAX)
      ),
      RepoAccess.signedIn(privateRepos)
    )
  private val ciBearer =
    ViewerContext(RequestIdentity.Bearer("ci-token"), RepoAccess.publicOnly)

  private def setupFixture(
      dbName: String
  ): IO[(ApiHarness, CountingObjectStore, Map[String, RepoId])] =
    for {
      database <- IO(TestPostgres.migrated(dbName))
      gets     <- Ref.of[IO, Int](0)
      backing   = InMemoryObjectStore.unsafeCreate
      objects   = new CountingObjectStore(backing, gets)
      harness   = new ApiHarness(database, backing)
      repoIds  <- Sessions.pooled(database.config).use { pool =>
                   val ingest  = SnapshotIngest.instance(pool, objects)
                   val upserts = List(
                     RepoCoordinates("acme", "orders", "main", Visibility.Public),
                     RepoCoordinates("acme", "billing", "main", Visibility.Internal),
                     RepoCoordinates("acme", "secrets", "main", Visibility.Private)
                   )
                   for {
                     ids <- pool.use { session =>
                              upserts.traverse(r =>
                                horizon.ingest.RepoIdentity.sql(session).record(r).map(r.name -> _)
                              )
                            }
                     // Public repo: main (2 tools to test deduplication), a feature branch,
                     // a release, and a non-matching file.
                     _ <- ingest.run(
                            snapshotRequest("acme", "orders", "1" * 40, "refs/heads/main"),
                            Stream.emits(
                              Vector(
                                textDoc(
                                  "src/main/resources/application.conf",
                                  "kafka.topic.orders = \"orders.created.v1\"\n" +
                                    "http.route = \"/api/v1/orders\"\n"
                                ),
                                textDoc(
                                  "modules/db/src/main/resources/db/migration/V1__orders.sql",
                                  "CREATE TABLE orders_ledger (id bigint);\n" +
                                    "-- kafka.topic.orders consumer offset\n"
                                ),
                                textDoc(
                                  "README.md",
                                  "# Orders Service\nUnrelated docs without target strings.\n"
                                )
                              )
                            )
                          )
                     // Second tool on same default branch: must NOT duplicate hits!
                     _ <- ingest.run(
                            snapshotRequest(
                              "acme",
                              "orders",
                              "1" * 40,
                              "refs/heads/main",
                              tool = "scip-typescript"
                            ),
                            Stream.emits(
                              Vector(
                                textDoc(
                                  "src/main/resources/application.conf",
                                  "kafka.topic.orders = \"orders.created.v1\"\n" +
                                    "http.route = \"/api/v1/orders\"\n"
                                )
                              )
                            )
                          )
                     // Feature branch: must NOT appear in cross-repo search (ADR 0027).
                     _ <- ingest.run(
                            snapshotRequest("acme", "orders", "2" * 40, "refs/heads/feature-wip"),
                            Stream.emits(
                              Vector(
                                textDoc(
                                  "branch_only.conf",
                                  "kafka.topic.orders = \"branch-only\"\n" +
                                    "BRANCH_ONLY_MARKER = true\n"
                                )
                              )
                            )
                          )
                     // Release snapshot: must NOT appear in searchText.
                     _ <- ingest.run(
                            snapshotRequest(
                              "acme",
                              "orders",
                              "3" * 40,
                              "refs/tags/v1.0.0",
                              kind = SnapshotKind.Release
                            ),
                            Stream.emits(
                              Vector(
                                textDoc("release_only.conf", "RELEASE_ONLY_MARKER = true\n")
                              )
                            )
                          )
                     // Internal repo
                     _ <- ingest.run(
                            snapshotRequest(
                              "acme",
                              "billing",
                              "4" * 40,
                              "refs/heads/main",
                              visibility = Visibility.Internal
                            ),
                            Stream.emits(
                              Vector(
                                textDoc(
                                  "config/billing.conf",
                                  "kafka.topic.payments = \"payments.settled\"\n" +
                                    "KAFKA.TOPIC.ORDERS = \"upper-case\"\n"
                                ),
                                textDoc(
                                  "noisy.txt",
                                  (1 to 15).map(n => s"NOISY_HIT line $n").mkString("\n") + "\n"
                                )
                              )
                            )
                          )
                     // Private repo
                     _ <- ingest.run(
                            snapshotRequest(
                              "acme",
                              "secrets",
                              "5" * 40,
                              "refs/heads/main",
                              visibility = Visibility.Private
                            ),
                            Stream.emits(
                              Vector(
                                textDoc(
                                  "vault.conf",
                                  "kafka.topic.orders = \"private-secret\"\n" +
                                    "PRIVATE_ONLY_SECRET = 12345\n"
                                )
                              )
                            )
                          )
                   } yield ids.toMap
                 }
    } yield (harness, objects, repoIds)

  private def runSearch(
      harness: ApiHarness,
      objects: ObjectStore[IO],
      viewer: ViewerContext,
      queryStr: String
  ): IO[caliban.GraphQLResponse[CalibanError]] =
    harness.withResources { resources =>
      val env = Env.live(resources.copy(objects = objects))
      runZio {
        GraphQLApi
          .build(env, horizon.queries.PersistedQuery.byHash(horizon.queries.McpQueries.all))
          .flatMap { api =>
            zio.ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
              interpreter
                .provideEnvironment(ZEnvironment(viewer))
                .executeRequest(GraphQLRequest(query = Some(queryStr)))
            }
          }
      }
    }

  private def runPersistedSearch(
      harness: ApiHarness,
      objects: ObjectStore[IO],
      viewer: ViewerContext,
      variables: Map[String, caliban.InputValue]
  ): IO[caliban.GraphQLResponse[CalibanError]] =
    harness.withResources { resources =>
      val env = Env.live(resources.copy(objects = objects))
      runZio {
        GraphQLApi
          .build(env, horizon.queries.PersistedQuery.byHash(horizon.queries.McpQueries.all))
          .flatMap { api =>
            zio.ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
              val req = GraphQLRequest(
                query = None,
                variables = Some(variables),
                extensions = Some(
                  Map(
                    "persistedQuery" -> caliban.InputValue.ObjectValue(
                      Map(
                        "version"    -> caliban.Value.IntValue(1),
                        "sha256Hash" -> caliban.Value.StringValue(
                          horizon.queries.McpQueries.SearchText.hash
                        )
                      )
                    )
                  )
                )
              )
              interpreter.provideEnvironment(ZEnvironment(viewer)).executeRequest(req)
            }
          }
      }
    }

  private def jsonOf(response: caliban.GraphQLResponse[CalibanError]): io.circe.Json =
    parse(response.data.toString).fold(err => unexpected(err.message), identity)

  test(
    "searchText enforces default-branch scope, deduplicates tools, enforces ACLs, and fetches only matching S3 blobs"
  ) {
    for {
      (harness, objects, repoIds) <- setupFixture("api_text_search_core")
      _                           <- objects.resetGetCount
      // Human without private grant sees public (orders) + internal (billing), NOT private,
      // NOT branch-only, NOT release-only, and NOT duplicated across tools.
      resp <- runSearch(
                harness,
                objects,
                humanViewer(),
                """{ searchText(query: "kafka.topic.orders") {
                  |    fileCount truncated
                  |    matches { repoOwner repoName path commitSha line column snippet }
                  |  } }""".stripMargin
              )
      getsAfterSearch <- objects.getCount
      // Anonymous caller (via persisted query) sees ONLY public repo.
      anonResp <- runPersistedSearch(
                    harness,
                    objects,
                    anonymous,
                    Map("query" -> caliban.Value.StringValue("kafka.topic.orders"))
                  )
      // Human WITH private grant sees private repo too.
      privResp <- runSearch(
                    harness,
                    objects,
                    humanViewer(Set(repoIds("secrets"))),
                    """{ searchText(query: "kafka.topic.orders") {
                      |    fileCount
                      |    matches { repoName path }
                      |  } }""".stripMargin
                  )
      // Feature branch and release-only markers are never returned.
      branchResp <- runSearch(
                      harness,
                      objects,
                      humanViewer(Set(repoIds("secrets"))),
                      """{ searchText(query: "BRANCH_ONLY_MARKER") { matches { path } } }"""
                    )
      releaseResp <- runSearch(
                       harness,
                       objects,
                       humanViewer(Set(repoIds("secrets"))),
                       """{ searchText(query: "RELEASE_ONLY_MARKER") { matches { path } } }"""
                     )
      // CI bearer is refused by ciOperationGate.
      ciResp <- runSearch(
                  harness,
                  objects,
                  ciBearer,
                  """{ searchText(query: "kafka.topic.orders") { matches { path } } }"""
                )
    } yield {
      val st      = jsonOf(resp).hcursor.downField("searchText")
      val matches = st.downField("matches").as[List[io.circe.Json]].toOption.getOrElse(Nil)
      val repos   = matches.map(m => m.hcursor.get[String]("repoName").toOption.get)
      val paths   = matches.map(m => m.hcursor.get[String]("path").toOption.get)

      val anonMatches =
        jsonOf(anonResp).hcursor
          .downField("searchText")
          .downField("matches")
          .as[List[io.circe.Json]]
          .toOption
          .getOrElse(Nil)
      val privRepos =
        jsonOf(privResp).hcursor
          .downField("searchText")
          .downField("matches")
          .as[List[io.circe.Json]]
          .toOption
          .getOrElse(Nil)
          .map(m => m.hcursor.get[String]("repoName").toOption.get)
          .toSet
      val branchMatches =
        jsonOf(branchResp).hcursor
          .downField("searchText")
          .downField("matches")
          .as[List[io.circe.Json]]
          .toOption
          .getOrElse(Nil)
      val releaseMatches =
        jsonOf(releaseResp).hcursor
          .downField("searchText")
          .downField("matches")
          .as[List[io.circe.Json]]
          .toOption
          .getOrElse(Nil)

      expect.all(
        resp.errors.isEmpty,
        // 3 files: billing/config/billing.conf, orders/V1__orders.sql, orders/application.conf
        // (application.conf is NOT duplicated despite 2 tools indexing main).
        matches.size == 3,
        st.get[Int]("fileCount").toOption.contains(3),
        st.get[Boolean]("truncated").toOption.contains(false),
        // Only the 3 candidate S3 blobs were fetched (README.md, noisy.txt, vault.conf skipped).
        getsAfterSearch == 3,
        repos == List("billing", "orders", "orders"),
        paths == List(
          "config/billing.conf",
          "modules/db/src/main/resources/db/migration/V1__orders.sql",
          "src/main/resources/application.conf"
        ),
        // Verify 0-based line/column and snippet on application.conf.
        matches(2).hcursor.get[Int]("line").toOption.contains(0),
        matches(2).hcursor.get[Int]("column").toOption.contains(0),
        matches(2).hcursor.get[String]("commitSha").toOption.contains("1" * 40),
        matches(2).hcursor
          .get[String]("snippet")
          .toOption
          .contains("kafka.topic.orders = \"orders.created.v1\""),
        // Anonymous sees only public `orders` (2 files).
        anonResp.errors.isEmpty,
        anonMatches.size == 2,
        anonMatches.forall(m => m.hcursor.get[String]("repoName").toOption.contains("orders")),
        // Granted private viewer sees all 3 repos.
        privResp.errors.isEmpty,
        privRepos == Set("billing", "orders", "secrets"),
        // Non-default branch and release are excluded.
        branchMatches.isEmpty,
        releaseMatches.isEmpty,
        // CI bearer rejected.
        ciResp.errors.nonEmpty
      )
    }
  }

  test(
    "searchText supports caseSensitive, regex, repository, excludeRepository, path substring/glob, and caps"
  ) {
    for {
      (harness, objects, _) <- setupFixture("api_text_search_filters")
      viewer                 = humanViewer()
      // Case-sensitive: only uppercase match in billing.conf
      csResp <- runSearch(
                  harness,
                  objects,
                  viewer,
                  """{ searchText(query: "KAFKA.TOPIC.ORDERS", caseSensitive: true) {
                    |    matches { repoName path line }
                    |  } }""".stripMargin
                )
      // Regex with alternation & word boundary
      reResp <- runSearch(
                  harness,
                  objects,
                  viewer,
                  """{ searchText(query: "kafka\\.topic\\.(orders|payments)\\b", regex: true) {
                    |    fileCount
                    |    matches { repoName path line }
                    |  } }""".stripMargin
                )
      // Path glob (*.conf) + excludeRepository (acme/orders)
      globResp <- runSearch(
                    harness,
                    objects,
                    viewer,
                    """{ searchText(
                      |    query: "kafka.topic",
                      |    path: "*.conf",
                      |    excludeRepository: { owner: "acme", name: "orders" }
                      |  ) { matches { repoName path } } }""".stripMargin
                  )
      // Path substring (db/migration/)
      subResp <- runSearch(
                   harness,
                   objects,
                   viewer,
                   """{ searchText(query: "kafka.topic", path: "db/migration/") {
                     |    matches { path }
                     |  } }""".stripMargin
                 )
      // Path glob with ? (V?__*.sql)
      qGlobResp <- runSearch(
                     harness,
                     objects,
                     viewer,
                     """{ searchText(query: "orders_ledger", path: "V?__*.sql") {
                       |    matches { path }
                       |  } }""".stripMargin
                   )
      // Per-file cap: noisy.txt has 15 matches, capped at MaxMatchesPerFile (10) -> truncated=true
      noisyResp <- runSearch(
                     harness,
                     objects,
                     viewer,
                     """{ searchText(query: "NOISY_HIT", first: 50) {
                       |    truncated fileCount
                       |    matches { line }
                       |  } }""".stripMargin
                   )
      // Unindexable global regex rejected, but allowed when repository is restricted
      badGlobalRe <- runSearch(
                       harness,
                       objects,
                       viewer,
                       """{ searchText(query: ".*", regex: true) { matches { path } } }"""
                     )
      scopedRe <- runSearch(
                    harness,
                    objects,
                    viewer,
                    """{ searchText(
                      |    query: "v[0-9]+",
                      |    regex: true,
                      |    repository: { owner: "acme", name: "orders" }
                      |  ) { matches { path line } } }""".stripMargin
                  )
      // Too-short query rejected
      shortResp <- runSearch(
                     harness,
                     objects,
                     viewer,
                     """{ searchText(query: "ab") { matches { path } } }"""
                   )
    } yield {
      def matchesOf(r: caliban.GraphQLResponse[CalibanError]): List[io.circe.Json] =
        jsonOf(r).hcursor
          .downField("searchText")
          .downField("matches")
          .as[List[io.circe.Json]]
          .toOption
          .getOrElse(Nil)

      val csMatches    = matchesOf(csResp)
      val reMatches    = matchesOf(reResp)
      val globMatches  = matchesOf(globResp)
      val subMatches   = matchesOf(subResp)
      val qGlobMatches = matchesOf(qGlobResp)
      val noisySt      = jsonOf(noisyResp).hcursor.downField("searchText")
      val noisyMatches = matchesOf(noisyResp)
      val scopedHits   = matchesOf(scopedRe)

      expect.all(
        csResp.errors.isEmpty,
        csMatches.size == 1,
        csMatches.head.hcursor.get[String]("repoName").toOption.contains("billing"),
        csMatches.head.hcursor.get[Int]("line").toOption.contains(1),
        // Regex matches billing.conf (lines 0 and 1), V1__orders.sql (line 1), application.conf (line 0)
        reResp.errors.isEmpty,
        reMatches.size == 4,
        // Glob *.conf excluding orders -> only billing/config/billing.conf (2 lines)
        globResp.errors.isEmpty,
        globMatches.size == 2,
        globMatches.forall(_.hcursor.get[String]("repoName").toOption.contains("billing")),
        // Substring db/migration/
        subResp.errors.isEmpty,
        subMatches.size == 1,
        subMatches.head.hcursor
          .get[String]("path")
          .toOption
          .contains("modules/db/src/main/resources/db/migration/V1__orders.sql"),
        // Glob V?__*.sql
        qGlobResp.errors.isEmpty,
        qGlobMatches.size == 1,
        // Per-file cap
        noisyResp.errors.isEmpty,
        noisyMatches.size == TextSearch.MaxMatchesPerFile,
        noisySt.get[Boolean]("truncated").toOption.contains(true),
        noisySt.get[Int]("fileCount").toOption.contains(1),
        // Global wildcard regex rejected, repo-scoped regex succeeds
        badGlobalRe.errors.nonEmpty,
        scopedRe.errors.isEmpty,
        scopedHits.nonEmpty,
        // Query < 3 chars rejected
        shortResp.errors.nonEmpty
      )
    }
  }
}
