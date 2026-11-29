package horizon.cli

import java.time.Instant

import scala.concurrent.duration.*

import cats.effect.unsafe.IORuntime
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
import horizon.ingest.{GitHasEverything, IngestWorker, TestGitMirrors}
import horizon.objects.InMemoryObjectStore
import horizon.scip.index.Fixtures

/** End-to-end tests exercising the CLI admin SQL layer and the full CI upload flow
  * (`AdminSql` → `UploadClient` → real Caliban `GraphQLRoutes` → streaming presigned PUT
  * → `finalizeIndexUpload` → `IngestWorker.runOnce` → `UploadClient.pollUntilDone`).
  */
object CliEndToEndSuite extends SimpleIOSuite {

  private given IORuntime = IORuntime.global

  private val rawIndex: ByteVector = ByteVector.view(Fixtures.bytes("java-common.index.scip"))

  private def runZio[A](task: Task[A]): IO[A] =
    IO.fromFuture(IO(Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))))

  test("AdminSql registers repos, rejects unknown repos on issue, and lists/revokes tokens") {
    val harness = ApiHarness.create("cli_admin_sql")
    Sessions.single(harness.database.config).use { session =>
      val admin = AdminSql.sql(session)
      for {
        missing <- admin.issueToken("ci", List(RepoSlug("acme", "missing")), None).attempt
        repoId  <- admin.registerRepo(
                    "acme",
                    "widgets",
                    "https://ghe.example.com/acme/widgets.git",
                    "main",
                    Visibility.Private
                  )
        // Re-registering with different casing updates the existing row instead of duplicating.
        sameId <- admin.registerRepo(
                    "Acme",
                    "Widgets",
                    "https://ghe.example.com/acme/widgets.git",
                    "main",
                    Visibility.Internal
                  )
        (tokenId, secret) <-
          admin.issueToken("jenkins", List(RepoSlug("acme", "widgets")), Some(7.days))
        listedBefore <- admin.listTokens()
        _            <- admin.revokeToken(tokenId)
        listedAfter  <- admin.listTokens()
        table         = AdminSql.formatTokenTable(listedAfter, Instant.now())
      } yield expect.all(
        missing.isLeft,
        repoId == sameId,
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
    val harness   = ApiHarness.create("cli_e2e_upload")
    val commitSha = "c" * 40

    harness.withResources { resources =>
      val env = Env.live(resources)
      for {
        mounted <- runZio(GraphQLRoutes.build(resources, env, GraphQLRoutes.DefaultApiPath))
        // Bootstrap repo and scoped upload token via AdminSql, the same flow an operator runs.
        (_, bearerToken) <- resources.pool.use { session =>
                              val admin = AdminSql.sql(session)
                              admin.registerRepo(
                                "acme",
                                "common",
                                "https://ghe.example.com/acme/common.git",
                                "main",
                                Visibility.Private
                              ) *> admin.issueToken(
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
                      rejected <- uploader
                                    .upload(
                                      UploadRequest(
                                        endpoint = endpoint,
                                        bearerToken = "invalid-token",
                                        indexPath = indexFile,
                                        org = "acme",
                                        name = "common",
                                        cloneUrl = "https://ghe.example.com/acme/common.git",
                                        defaultBranch = "main",
                                        visibility = Visibility.Private,
                                        commitSha = commitSha,
                                        ref = "refs/heads/main",
                                        kind = SnapshotKind.BranchHead,
                                        toolName = "scip-java"
                                      )
                                    )
                                    .attempt
                      enqueued <- uploader.upload(
                                    UploadRequest(
                                      endpoint = endpoint,
                                      bearerToken = bearerToken,
                                      indexPath = indexFile,
                                      org = "acme",
                                      name = "common",
                                      cloneUrl = "https://ghe.example.com/acme/common.git",
                                      defaultBranch = "main",
                                      visibility = Visibility.Private,
                                      commitSha = commitSha,
                                      ref = "refs/heads/main",
                                      kind = SnapshotKind.BranchHead,
                                      toolName = "scip-java"
                                    )
                                  )
                      worker = IngestWorker.instance(
                                 resources.pool,
                                 harness.objects,
                                 TestGitMirrors.always(GitHasEverything),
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
                    } yield (rejected, enqueued, claimed, polled, docCount)
                  }
      } yield {
        val (rejected, enqueued, claimed, polled, docCount) = result
        expect.all(
          rejected.isLeft,
          enqueued.status == "QUEUED",
          claimed,
          polled.id == enqueued.id,
          polled.isReady,
          polled.documentsIngested == 26,
          docCount == 26L
        )
      }
    }
  }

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
