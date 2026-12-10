package horizon.cli

import java.time.Instant

import scala.concurrent.duration.*

import cats.data.NonEmptyList
import cats.effect.{ExitCode, IO, Resource}
import cats.syntax.all.*
import fs2.Chunk
import fs2.io.file.Files
import org.http4s.client.Client
import org.http4s.server.Router
import org.http4s.{Method, Request, Response, Status, Uri}
import org.scip_code.scip as wire
import scodec.bits.ByteVector
import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite
import zio.interop.catz.*
import zio.{Runtime, Task, Unsafe}

import horizon.api.http.GraphQLRoutes
import horizon.api.{ApiHarness, Env}
import horizon.client.GraphQLClient
import horizon.db.{Sessions, SnapshotKind, Visibility}
import horizon.ingest.{IngestWorker, PackageAlias, ReleaseClaim, ResolvedDependency}
import horizon.mcp.tools.SymbolScope
import horizon.mcp.{AgentTools, ToolInputError}
import horizon.objects.InMemoryObjectStore
import horizon.scip.index.{Fixtures, ToolInfo}

/** End-to-end tests exercising the CLI admin SQL layer and the full CI upload flow
  * (`AdminSql` → `UploadClient` → real Caliban `GraphQLRoutes` → streaming presigned PUT
  * → `finalizeIndexUpload` → `IngestWorker.runOnce` → `UploadClient.pollUntilDone`).
  */
object CliEndToEndSuite extends SimpleIOSuite {

  private val rawIndex: ByteVector = ByteVector.view(Fixtures.bytes("java-common.index.scip"))

  private def runZio[A](task: Task[A]): IO[A] =
    IO.fromFuture(IO(Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))))

  test("AdminSql registers repos, rejects unknown repos on issue, and lists/revokes tokens") {
    val harness = ApiHarness.create("cli_admin_sql")
    Sessions.single(harness.database.config).use { session =>
      val admin = AdminSql.sql(session)
      for {
        missing    <- admin.issueToken("ci", List(RepoSlug("acme", "missing")), None).attempt
        mavenReg   <- admin.registerRepo("maven:com.google.guava", "guava", "main").attempt
        repoId     <- admin.registerRepo("acme", "widgets", "main")
        registered <- visibilityOf(session, repoId)
        // An upload records GHE's answer; re-registering must not undo it.
        _ <- session.execute(
               sql"UPDATE repo SET visibility = 'public' WHERE id = ${horizon.db.Codecs.repoId}".command
             )(repoId)
        // Re-registering with different casing finds the existing row instead of duplicating,
        // and leaves its default branch alone, as it does its visibility.
        sameId       <- admin.registerRepo("Acme", "Widgets", "develop")
        reRegistered <- visibilityOf(session, repoId)
        branch       <- session.unique(
                    sql"SELECT default_branch FROM repo WHERE id = ${horizon.db.Codecs.repoId}"
                      .query(skunk.codec.all.text)
                  )(repoId)
        (tokenId, secret) <-
          admin.issueToken("jenkins", List(RepoSlug("acme", "widgets")), Some(7.days))
        listedBefore <- admin.listTokens()
        _            <- admin.revokeToken(tokenId)
        listedAfter  <- admin.listTokens()
        table         = AdminSql.formatTokenTable(listedAfter, Instant.now())
      } yield expect.all(
        missing.isLeft,
        mavenReg.isLeft,
        repoId == sameId,
        registered == "private",
        reRegistered == "public",
        branch == "main",
        secret.nonEmpty,
        listedBefore.map(_.id) == List(tokenId),
        listedBefore.head.repos == List("acme/widgets"),
        listedBefore.head.revokedAt.isEmpty,
        listedAfter.head.revokedAt.isDefined,
        table.contains("revoked"),
        !table.contains(secret)
      )
    }
  }

  test(
    "UploadClient uploads a real SCIP index end-to-end through GraphQL, S3 PUT, worker, and poll"
  ) {
    val harness   = ApiHarness.create("cli_e2e_upload", ApiHarness.gheSaying(Visibility.Internal))
    val commitSha = "c" * 40

    harness.withResources { resources =>
      val env = Env.live(resources)
      for {
        mounted <- runZio(GraphQLRoutes.build(resources, env, GraphQLRoutes.DefaultApiPath))
        // Bootstrap repo and scoped upload token via AdminSql, the same flow an operator runs.
        (_, bearerToken) <- resources.pool.use { session =>
                              val admin = AdminSql.sql(session)
                              admin.registerRepo("acme", "common", "main") *> admin.issueToken(
                                "ci-runner",
                                List(RepoSlug("acme", "common")),
                                None
                              )
                            }
        client   = localClient(mounted, harness.objects)
        uploader = UploadClient.instance(client)
        endpoint = UploadClient.graphqlEndpoint(Uri.unsafeFromString("https://horizon.local"))
        result  <- Files[IO].tempFile.use { indexFile =>
                    for {
                      _ <- fs2.Stream
                             .chunk(Chunk.byteVector(rawIndex))
                             .through(Files[IO].writeAll(indexFile))
                             .compile
                             .drain
                      // ADR 0030: nothing there yet, so the job would build and upload.
                      before   <- uploader.isIndexed(indexed(endpoint, bearerToken, commitSha))
                      rejected <- uploader
                                    .upload(
                                      UploadRequest(
                                        endpoint = endpoint,
                                        bearerToken = "invalid-token",
                                        indexPath = indexFile,
                                        org = "acme",
                                        name = "common",
                                        defaultBranch = "main",
                                        commitSha = commitSha,
                                        ref = "refs/heads/main",
                                        kind = SnapshotKind.BranchHead,
                                        tools = Vector(ToolInfo("scip-java", "0.10.0")),
                                        gheToken = Some("ghp_ci")
                                      )
                                    )
                                    .attempt
                      enqueued <-
                        uploader.upload(
                          UploadRequest(
                            endpoint = endpoint,
                            bearerToken = bearerToken,
                            indexPath = indexFile,
                            org = "acme",
                            name = "common",
                            defaultBranch = "main",
                            commitSha = commitSha,
                            ref = "refs/heads/main",
                            kind = SnapshotKind.BranchHead,
                            tools = Vector(ToolInfo("scip-java", "0.10.0")),
                            gheToken = Some("ghp_ci"),
                            dependencies = Some(
                              Vector(
                                ResolvedDependency(
                                  "maven/org.slf4j/slf4j-api",
                                  "2.0.9",
                                  Some(horizon.db.DependencyScope.Provided)
                                ),
                                ResolvedDependency(
                                  "maven/org.apache.logging.log4j/log4j-core",
                                  "2.14.1"
                                )
                              )
                            ),
                            packageAliases = Vector(
                              PackageAlias("maven/com.acme/common_3", "maven/com.acme/common_2.13"),
                              PackageAlias(
                                "maven/com.acme/bundle",
                                "maven/com.acme/common_3",
                                Some(("7.0.0", "1.0.0"))
                              )
                            )
                          )
                        )
                      worker = IngestWorker.instance(
                                 resources.pool,
                                 harness.objects,
                                 "cli-test-worker"
                               )
                      claimed <- worker.runOnce
                      polled  <- uploader.pollUntilDone(
                                  endpoint = endpoint,
                                  bearerToken = bearerToken,
                                  jobId = enqueued.id,
                                  interval = 10.millis,
                                  timeout = 5.seconds,
                                  onPoll = _ => IO.unit
                                )
                      docCount <- resources.pool.use(
                                    _.unique(sql"SELECT count(*) FROM document".query(int8))
                                  )
                      recorded <- resources.pool.use(
                                    _.unique(
                                      sql"SELECT visibility FROM repo WHERE ghe_name = 'common'"
                                        .query(text)
                                    )
                                  )
                      dependencies <-
                        resources.pool.use(
                          _.unique(
                            sql"""SELECT s.has_dependency_list, count(sd.package_id), string_agg(sd.scope, ',')
                                                  FROM snapshot s
                                                  LEFT JOIN snapshot_dependency sd ON sd.snapshot_id = s.id
                                                 GROUP BY s.id""".query(bool *: int8 *: text.opt)
                          )
                        )
                      after  <- uploader.isIndexed(indexed(endpoint, bearerToken, commitSha))
                      tagged <- uploader.isIndexed(
                                  indexed(endpoint, bearerToken, commitSha)
                                    .copy(ref = "refs/tags/v1.0.0", kind = SnapshotKind.Release)
                                )
                      notAToken <- uploader
                                     .isIndexed(indexed(endpoint, "invalid-token", commitSha))
                                     .attempt
                      // ADR 0049, 0051: what the upload said of itself is the snapshot's.
                      described <- resources.pool.use { session =>
                                     for {
                                       tools <- session.execute(
                                                  sql"SELECT name, version FROM snapshot_tool"
                                                    .query(text *: text)
                                                )
                                       aliases <-
                                         session.unique(
                                           sql"SELECT count(*) FROM snapshot_package_alias"
                                             .query(int8)
                                         )
                                       copies <-
                                         session.unique(
                                           sql"SELECT count(*) FROM package_copy".query(int8)
                                         )
                                     } yield (tools, aliases, copies)
                                   }
                      // ADR 0050: the tag's job asks for the branch's snapshot to be its
                      // release. The index is a leaf's and provides nothing, so no version
                      // is backed by it, until it provides the package the release names.
                      mark = MarkReleaseRequest(
                               endpoint = endpoint,
                               bearerToken = bearerToken,
                               org = "acme",
                               name = "common",
                               commitSha = commitSha,
                               ref = "refs/tags/v1.0.0",
                               claim = ReleaseClaim.Version("1.0.0"),
                               gheToken = Some("ghp_ci")
                             )
                      unbacked <- uploader.markRelease(mark)
                      _        <- resources.pool.use { session =>
                             session.execute(
                               sql"""WITH published AS (
                                       INSERT INTO package (name, version)
                                       VALUES ('maven/com.acme/common', '1.0.0') RETURNING id
                                     )
                                     INSERT INTO package_provided_by (package_id, snapshot_id)
                                     SELECT published.id, s.id FROM published, snapshot s""".command
                             )
                           }
                      marked <- uploader.markRelease(
                                  mark.copy(claim =
                                    ReleaseClaim.Packages(List("maven/com.acme/common" -> "1.0.0"))
                                  )
                                )
                      released <- uploader.isIndexed(
                                    indexed(endpoint, bearerToken, commitSha)
                                      .copy(ref = "refs/tags/v1.0.0", kind = SnapshotKind.Release)
                                  )
                    } yield (
                      (rejected, enqueued, claimed, polled, docCount, recorded),
                      (before, after, tagged, notAToken, dependencies),
                      (described, unbacked, marked, released)
                    )
                  }
      } yield {
        val (
          (rejected, enqueued, claimed, polled, docCount, recorded),
          (before, after, tagged, notAToken, dependencies),
          (described, unbacked, marked, released)
        ) =
          result
        expect.all(
          !before,
          after,
          // The same commit, tagged: its release is still to be uploaded.
          !tagged,
          notAToken.isLeft,
          // Over HTTP, as the CLI sees it: the refusal's own words, not Caliban's
          // "Effect failure".
          rejected.left.exists(_.getMessage.contains("not authorized to upload for acme/common")),
          enqueued.status == "QUEUED",
          claimed,
          polled.id == enqueued.id,
          polled.isReady,
          polled.documentsIngested == 26,
          docCount == 26L,
          // Registered private; the upload recorded what GHE says, through `--ghe-token`.
          recorded == "internal",
          // ADR 0036: the list the CLI sent is the snapshot's.
          // The scope crosses the wire as the GraphQL enum's value.
          dependencies == (true, 2L, Some("provided")),
          // One tool, as the upload named it; an alias, and a copy that is one too, kept
          // for the repository since `main` is its default branch.
          described == (List(("scip-java", "0.10.0")), 2L, 1L),
          !unbacked,
          marked,
          // The same question as `tagged`, now that the head carries the tag's release.
          released
        )
      }
    }
  }

  test(
    "a signed-in human GHE lets push uploads with their `horizon login` session, finalize and poll included"
  ) {
    val harness   = ApiHarness.create("cli_e2e_human_upload", ApiHarness.gheSaying(Visibility.Public))
    val commitSha = "d" * 40

    harness.withResources { resources =>
      val env = Env.live(resources)
      for {
        mounted <- runZio(GraphQLRoutes.build(resources, env, GraphQLRoutes.DefaultApiPath))
        bearer  <- resources.pool
                    .use { session =>
                      horizon.auth.AppUsers.sql(session).upsert(7L, "alice").flatMap { userId =>
                        horizon.auth.UserSessions
                          .sql(session, resources.sessionCipher)
                          .create(userId, "ghu_alice", Nil, 1.day)
                      }
                    }
                    .map(_.bearerValue)
        uploader = UploadClient.instance(localClient(mounted, harness.objects))
        endpoint = UploadClient.graphqlEndpoint(Uri.unsafeFromString("https://horizon.local"))
        polled  <- Files[IO].tempFile.use { indexFile =>
                    fs2.Stream
                      .chunk(Chunk.byteVector(rawIndex))
                      .through(Files[IO].writeAll(indexFile))
                      .compile
                      .drain *>
                      uploader
                        .upload(
                          UploadRequest(
                            endpoint = endpoint,
                            bearerToken = bearer,
                            indexPath = indexFile,
                            org = "acme",
                            name = "manual",
                            defaultBranch = "main",
                            commitSha = commitSha,
                            ref = "refs/heads/main",
                            kind = SnapshotKind.BranchHead,
                            tools = Vector(ToolInfo("scip-java", "0.10.0"))
                          )
                        )
                        .flatTap(_ =>
                          IngestWorker
                            .instance(resources.pool, harness.objects, "cli-human")
                            .runOnce
                        )
                        .flatMap(enqueued =>
                          uploader.pollUntilDone(
                            endpoint,
                            bearer,
                            enqueued.id,
                            10.millis,
                            5.seconds,
                            _ => IO.unit
                          )
                        )
                  }
        recorded <-
          resources.pool.use(
            _.unique(sql"SELECT visibility FROM repo WHERE ghe_name = 'manual'".query(text))
          )
      } yield expect.all(polled.isReady, recorded == "public")
    }
  }

  test(
    "repositories that state the same coordinates and upload with --all-packages-local are each their own"
  ) {
    // ADR 0053, end to end: `horizon upload` itself over a real index file and targetroot,
    // the real worker, and the tools asking by hash through the api, as a signed-in human.
    val harness =
      ApiHarness.create("cli_e2e_local_packages", ApiHarness.gheSaying(Visibility.Internal))

    // What every service's build states for the module it declares from the template.
    val Templated =
      "scip-java maven maven/com.acme/generated-models_3 0.1.0 orders/v1/OrdersApiGen#"
    val LocalGen                       = "scip-java maven ./maven/com.acme/generated-models . orders/v1/OrdersApiGen#"
    val Functor                        = "scip-java maven maven/org.typelevel/cats-core_3 2.13.0 cats/Functor#"
    def shape(version: String): String =
      s"scip-smithy maven maven/com.acme/orders $version orders/v1/OrdersApi#"

    def occurrence(symbol: String, line: Int, start: Int, roles: Int = 0): wire.Occurrence =
      wire.Occurrence.newBuilder
        .setSymbol(symbol)
        .setSymbolRoles(roles)
        .setSingleLineRange(
          wire.SingleLineRange.newBuilder
            .setLine(line)
            .setStartCharacter(start)
            .setEndCharacter(start + 6)
        )
        .build
    def implementing(symbol: String, parent: String): wire.SymbolInformation =
      wire.SymbolInformation.newBuilder
        .setSymbol(symbol)
        .addRelationships(wire.Relationship.newBuilder.setSymbol(parent).setIsImplementation(true))
        .build
    def index(tool: String)(documents: wire.Document.Builder*): wire.Index =
      documents
        .foldLeft(
          wire.Index.newBuilder.setMetadata(
            wire.Metadata.newBuilder
              .setProjectRoot("file:///ci/checkout/")
              .setToolInfo(wire.ToolInfo.newBuilder.setName(tool).setVersion("1"))
          )
        )(_.addDocuments(_))
        .build

    // A service: the templated module, generated from the schema version the service pins
    // (the bridge's edge, ADR 0048), the service's own class implementing it, and a second
    // module of the build with a class of the same name, which implements nothing.
    def service(name: String, schema: String): wire.Index = {
      val impl  = s"scip-java maven maven/com.acme/${name}_3 0.1.0 acme/OrdersImpl#"
      val tools = s"scip-java maven maven/com.acme/$name-tools_3 0.1.0 acme/OrdersImpl#"
      index("scip-java")(
        wire.Document.newBuilder
          .setRelativePath("gen/OrdersApiGen.scala")
          .setLanguage("scala")
          .addOccurrences(occurrence(Templated, 2, 6, roles = 1))
          .addSymbols(implementing(Templated, shape(schema))),
        wire.Document.newBuilder
          .setRelativePath("src/OrdersImpl.scala")
          .setLanguage("scala")
          .addOccurrences(occurrence(impl, 3, 6, roles = 1))
          .addOccurrences(occurrence(Templated, 3, 30))
          .addOccurrences(occurrence(Functor, 5, 10))
          .addSymbols(implementing(impl, Templated)),
        wire.Document.newBuilder
          .setRelativePath("tools/OrdersImpl.scala")
          .setLanguage("scala")
          .addOccurrences(occurrence(tools, 1, 6, roles = 1))
      )
    }
    // What the two classes of one name are called once their packages are local.
    def localImpl(module: String): String =
      s"scip-java maven ./maven/com.acme/$module . acme/OrdersImpl#"
    // The model's own repository publishes it, and uploads without the flag.
    val models = index("scip-smithy")(
      wire.Document.newBuilder
        .setRelativePath("model/orders.smithy")
        .setLanguage("smithy")
        .addOccurrences(occurrence(shape("2.4.0"), 4, 8, roles = 1))
    )

    harness.withResources { resources =>
      val env = Env.live(resources)
      for {
        mounted <- runZio(
                     GraphQLRoutes.build(
                       resources,
                       env,
                       GraphQLRoutes.DefaultApiPath,
                       persistedQueries = horizon.api.Main.PersistedQueries
                     )
                   )
        repositories      = List("service-a", "service-b", "models")
        (_, uploadToken) <- resources.pool.use { session =>
                              val admin = AdminSql.sql(session)
                              repositories.traverse_(admin.registerRepo("acme", _, "main")) *>
                                admin.issueToken("ci", repositories.map(RepoSlug("acme", _)), None)
                            }
        client = localClient(mounted, harness.objects)
        base   = Uri.unsafeFromString("https://horizon.local")
        worker = IngestWorker.instance(resources.pool, harness.objects, "cli-local-packages")
        // `horizon upload --wait`, the command itself, from a checkout holding the index
        // and what the build left in its targetroot. The worker runs beside it, since the
        // command returns once its job is ready.
        upload = (repo: String, commit: String, built: wire.Index, local: Boolean) =>
                   Files[IO].tempDirectory.use { root =>
                     val file                                                        = root / "index.scip"
                     val targetroot                                                  = root / "target" / "scip-targetroot"
                     def write(path: fs2.io.file.Path, bytes: Array[Byte]): IO[Unit] =
                       fs2.Stream
                         .chunk(Chunk.array(bytes))
                         .through(Files[IO].writeAll(path))
                         .compile
                         .drain
                     val options = UploadOptions(
                       url = base,
                       indexes = NonEmptyList.one(IndexArgument(file, None)),
                       repo = RepoSlug("acme", repo),
                       defaultBranch = "main",
                       commit = Some(commit),
                       ref = "refs/heads/main",
                       kind = SnapshotKind.BranchHead,
                       token = Some(uploadToken),
                       gheToken = Some("ghp_ci"),
                       oidcAudience = "horizon",
                       waitForReady = true,
                       pollInterval = 10.millis,
                       waitTimeout = 10.seconds,
                       sourceRoot = Some(root),
                       fillText = true,
                       allPackagesLocal = local
                     )
                     for {
                       _ <- write(file, built.toByteArray)
                       _ <- Files[IO].createDirectories(targetroot)
                       // One line of each file names the templated package, and one does not.
                       _ <- write(
                              targetroot / "app.aliases.txt",
                              ("maven/com.acme/generated-models_3 maven/com.acme/generated-models_2.13\n" +
                                "maven/com.acme/other_3 maven/com.acme/other_2.13\n").getBytes(
                                "UTF-8"
                              )
                            )
                       _ <- write(
                              targetroot / "app.dependency-scopes.txt",
                              ("com.acme\tgenerated-models_3\t0.1.0\tcompile\n" +
                                "org.typelevel\tcats-core_3\t2.13.0\tcompile\n").getBytes("UTF-8")
                            )
                       exit <- (
                                 Main.upload(options, client),
                                 (IO.sleep(10.millis) *> worker.runOnce).iterateUntil(identity)
                               ).parMapN((exit, _) => exit)
                     } yield exit
                   }
        exitA <- upload("service-a", "a" * 40, service("service-a", "2.4.0"), true)
        exitB <- upload("service-b", "b" * 40, service("service-b", "1.9.0"), true)
        exitM <- upload("models", "e" * 40, models, false)
        // What each upload stated beside its index, as its snapshot has it.
        stated = (repo: String) =>
                   resources.pool.use { session =>
                     for {
                       aliases <- session.execute(
                                    sql"""SELECT a.name_a, a.name_b
                                            FROM snapshot_package_alias a
                                            JOIN snapshot s ON s.id = a.snapshot_id
                                            JOIN repo r ON r.id = s.repo_id
                                           WHERE r.ghe_name = $text
                                           ORDER BY a.name_a""".query(text *: text)
                                  )(repo)
                       dependencies <- session.execute(
                                         sql"""SELECT p.name
                                                 FROM snapshot_dependency d
                                                 JOIN package p ON p.id = d.package_id
                                                 JOIN snapshot s ON s.id = d.snapshot_id
                                                 JOIN repo r ON r.id = s.repo_id
                                                WHERE r.ghe_name = $text
                                                ORDER BY p.name""".query(text)
                                       )(repo)
                     } yield (aliases, dependencies)
                   }
        statedA <- stated("service-a")
        statedM <- stated("models")
        reader  <- resources.pool
                    .use { session =>
                      horizon.auth.AppUsers.sql(session).upsert(9L, "reader").flatMap { userId =>
                        horizon.auth.UserSessions
                          .sql(session, resources.sessionCipher)
                          .create(userId, "ghu_reader", Nil, 1.day)
                      }
                    }
                    .map(_.bearerValue)
        tools = AgentTools.instance(GraphQLClient.instance(client, base, Some(reader)), None)
        inA   = Some(SymbolScope("acme/service-a"))
        inB   = Some(SymbolScope("acme/service-b"))

        describedA <- tools.describeSymbol(Some(LocalGen), inA)
        describedB <- tools.describeSymbol(Some(LocalGen), inB)
        alone      <- tools.describeSymbol(Some(LocalGen)).attempt
        templated  <- tools.describeSymbol(Some(Templated)).attempt
        ofShape    <- tools.findImplementations(100, Some(shape("2.4.0")))
        ofGenA     <- tools.findImplementations(100, Some(LocalGen), inA)
        usesA      <- tools.findReferences(100, Some(LocalGen), inA)
        ofFunctor  <- tools.findReferences(100, Some(Functor))
        ownImpl    <- tools.describeSymbol(Some(localImpl("service-a")), inA)
        toolsImpl  <- tools.describeSymbol(Some(localImpl("service-a-tools")), inA)
        stored     <- resources.pool.use { session =>
                    for {
                      ours <- session.unique(
                                sql"""SELECT count(*) FROM symbol
                                       WHERE pkg_name LIKE 'maven/com.acme/%\_3' ESCAPE '\'"""
                                  .query(int8)
                              )
                      provided <- session.execute(
                                    sql"""SELECT DISTINCT p.name FROM package p
                                            JOIN package_provided_by pp ON pp.package_id = p.id
                                           ORDER BY p.name""".query(text)
                                  )
                    } yield (ours, provided)
                  }
      } yield {
        val genA                                                                        = ("acme/service-a", "gen/OrdersApiGen.scala")
        val genB                                                                        = ("acme/service-b", "gen/OrdersApiGen.scala")
        val implA                                                                       = ("acme/service-a", "src/OrdersImpl.scala")
        val implB                                                                       = ("acme/service-b", "src/OrdersImpl.scala")
        def places(locations: List[horizon.mcp.tools.Location]): List[(String, String)] =
          locations.map(l => (l.repository, l.path))
        // The command waited for each job, and each ended ready.
        expect.same(List.fill(3)(ExitCode.Success), List(exitA, exitB, exitM)) and
          // A package made local is no longer a package: the service's upload leaves it out
          // of the aliases and the dependency list it states. The model's upload, without
          // the flag, states both lines of each file.
          expect.same(
            (
              List("maven/com.acme/other_2.13" -> "maven/com.acme/other_3"),
              List("maven/org.typelevel/cats-core_3")
            ),
            statedA
          ) and
          expect.same(
            (
              List(
                "maven/com.acme/generated-models_2.13" -> "maven/com.acme/generated-models_3",
                "maven/com.acme/other_2.13"            -> "maven/com.acme/other_3"
              ),
              List("maven/com.acme/generated-models_3", "maven/org.typelevel/cats-core_3")
            ),
            statedM
          ) and
          // Nothing of either service is stored under the coordinates its build stated, and
          // the only package anyone provides is the one that is published.
          expect.same((0L, List("maven/com.acme/orders")), stored) and
          // One string, two symbols: each repository's own definition, with the schema
          // version that repository generated from.
          expect.same(List(genA), places(describedA.definition.toList)) and
          expect.same(List(genA), places(describedA.definitions)) and
          expect.same(List(shape("2.4.0")), describedA.supertypes.map(_.symbol)) and
          expect.same(List(genB), places(describedB.definitions)) and
          expect.same(List(shape("1.9.0")), describedB.supertypes.map(_.symbol)) and
          // Two modules of one repository with a class of one name: two symbols, each with
          // its own definition and its own supertypes.
          expect.same(List(implA), places(ownImpl.definitions)) and
          expect.same(List(LocalGen), ownImpl.supertypes.map(_.symbol)) and
          expect.same(
            List(("acme/service-a", "tools/OrdersImpl.scala")),
            places(toolsImpl.definitions)
          ) and
          expect.same(Nil, toolsImpl.supertypes.map(_.symbol)) and
          // Its string alone does not say whose it is, and the templated name names nothing.
          expect(
            alone.left.exists {
              case ToolInputError(message) => message.contains("pass in with it")
              case _                       => false
            },
            alone.toString
          ) and
          expect(templated.isLeft, templated.toString) and
          // The published shape is implemented in both services, at whichever version each
          // pins, and every entry says whose it is.
          expect.same(Set(genA, implA, genB, implB), places(ofShape.locations).toSet) and
          expect.same(4, ofShape.locations.size) and
          // A service's generated trait is implemented by that service's class alone.
          expect.same(List(implA), places(ofGenA.locations)) and
          expect.same((1, List(implA)), (usesA.totalCount, places(usesA.locations))) and
          // A dependency's symbol kept its name, and still joins the two repositories.
          expect.same(Set(implA, implB), places(ofFunctor.locations).toSet)
      }
    }
  }

  /** `isIndexed` for `acme/common` at `commitSha` on `main`, as an upload token asks it. */
  private def indexed(endpoint: Uri, bearerToken: String, commitSha: String): IndexedRequest =
    IndexedRequest(
      endpoint = endpoint,
      bearerToken = bearerToken,
      org = "acme",
      name = "common",
      commitSha = commitSha,
      ref = "refs/heads/main",
      kind = SnapshotKind.BranchHead,
      gheToken = Some("ghp_ci")
    )

  private def visibilityOf(session: skunk.Session[IO], repoId: horizon.scip.RepoId): IO[String] =
    session.unique(
      sql"SELECT visibility FROM repo WHERE id = ${horizon.db.Codecs.repoId}".query(text)
    )(repoId)

  /** Bridges `UploadClient`'s http4s `Client[IO]` directly to the real Caliban
    * `GraphQLRoutes` (`POST /api/graphql`) and to `InMemoryObjectStore` (`PUT memory://...`).
    */
  private def localClient(
      mounted: GraphQLRoutes.Mounted,
      objects: InMemoryObjectStore
  ): Client[IO] = {
    val httpApp = Router(s"/${GraphQLRoutes.DefaultApiPath}" -> mounted.graphql).orNotFound
    Client[IO] { (request: Request[IO]) =>
      Resource.eval {
        if request.method == Method.PUT && request.uri.scheme.exists(_.value == "memory") then {
          val key = request.uri.path.renderString.stripPrefix("/")
          request.body.compile.to(ByteVector).flatMap { bytes =>
            objects.put(key, bytes).as(Response[IO](Status.Ok))
          }
        } else {
          for {
            bodyBytes <- request.body.compile.to(ByteVector)
            zioReq     = Request[Task](
                       method = request.method,
                       uri = request.uri,
                       headers = request.headers,
                       body = fs2.Stream.chunk(Chunk.byteVector(bodyBytes))
                     )
            zioResp   <- runZio(httpApp.run(zioReq))
            respBytes <- runZio(zioResp.body.compile.to(ByteVector))
          } yield Response[IO](
            status = zioResp.status,
            headers = zioResp.headers,
            body = fs2.Stream.chunk(Chunk.byteVector(respBytes))
          )
        }
      }
    }
  }
}
