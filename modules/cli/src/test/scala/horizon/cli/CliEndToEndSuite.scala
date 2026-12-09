package horizon.cli

import java.time.Instant

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import fs2.Chunk
import fs2.io.file.Files
import org.http4s.client.Client
import org.http4s.server.Router
import org.http4s.{Method, Request, Response, Status, Uri}
import scodec.bits.ByteVector
import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite
import zio.interop.catz.*
import zio.{Runtime, Task, Unsafe}

import horizon.api.http.GraphQLRoutes
import horizon.api.{ApiHarness, Env}
import horizon.db.{Sessions, SnapshotKind, Visibility}
import horizon.ingest.{IngestWorker, PackageAlias, ReleaseClaim, ResolvedDependency}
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
