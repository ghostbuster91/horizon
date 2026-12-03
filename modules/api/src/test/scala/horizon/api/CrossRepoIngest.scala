package horizon.api

import java.net.URI
import java.time.Instant

import caliban.GraphQLRequest
import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.circe.{ACursor, Decoder}
import zio.{Runtime, Unsafe, ZEnvironment, ZIO}

import horizon.auth.{AuthenticatedSession, UploadTokens, UserId}
import horizon.db.Visibility
import horizon.ingest.IngestWorker

import CrossRepoFixture.*

/** The four fixture repositories of [[CrossRepoFixture]], uploaded through the CI control
  * plane and ingested by the real worker into a database of their own — the state
  * `CrossRepoEndToEndSuite` checks over GraphQL, and that any other end-to-end suite (the
  * MCP server's, in `cli`) can serve.
  */
object CrossRepoIngest {

  private given IORuntime = IORuntime.global

  /** What the shared ingest left behind: how many jobs the worker claimed, and what
    * `ingestJob` reported for each upload afterwards, to a human who may read the
    * repository (`jobs`) and to the upload token that made the upload (`jobsAsUploader`).
    */
  final case class Ingested(
      harness: ApiHarness,
      claimed: Int,
      jobs: List[(RepoFixture, Job)],
      jobsAsUploader: List[(RepoFixture, Job)]
  )

  final case class Job(status: String, documentsIngested: Int, snapshot: Option[JobSnapshot])
      derives Decoder
  final case class JobSnapshot(commitSha: String) derives Decoder
  private final case class Created(uploadId: String, presignedPutUrl: String) derives Decoder
  private final case class Enqueued(id: String, status: String) derives Decoder

  /** Each caller names its own database, so suites never share one. */
  def resource(database: String): Resource[IO, Ingested] =
    Resource.eval {
      val harness = ApiHarness.create(database, ApiHarness.gheSaying(Visibility.Internal))
      harness.withEnv(env => ingestAll(harness, env))
    }

  def ingestAll(harness: ApiHarness, env: Env): IO[Ingested] =
    for {
      repoIds <- repos.traverse(repo => IO(harness.repo(Org, repo.name)))
      // One scoped upload token for all four repos: spec §5's non-Actions fallback, which
      // the OIDC-less test environment needs, and which `createIndexUpload` checks against
      // the repository each mutation names.
      issued     <- env.resources.pool.use(UploadTokens.sql(_).issue("cross-repo-e2e", repoIds, None))
      ci          = ViewerContext(RequestIdentity.Bearer(issued._2), RepoAccess.publicOnly)
      queued     <- repos.traverse(repo => upload(harness, env, ci, repo).tupleLeft(repo))
      worker      = IngestWorker.instance(env.resources.pool, harness.objects, "cross-repo-e2e")
      claimed    <- drain(worker, 0)
      finished   <- queued.traverse((repo, jobId) => job(env, reader, jobId).tupleLeft(repo))
      asUploader <- queued.traverse((repo, jobId) => job(env, ci, jobId).tupleLeft(repo))
    } yield Ingested(harness, claimed, finished, asUploader)

  /** A signed-in human with no private grants: the fixture repositories are internal. */
  private val reader: ViewerContext = ViewerContext(
    RequestIdentity.Human(AuthenticatedSession(UserId(1L), "octocat", "token", Nil, Instant.MAX)),
    RepoAccess.signedIn(Set.empty)
  )

  private def job(env: Env, viewer: ViewerContext, jobId: String): IO[Job] =
    graphql[Job](
      env,
      viewer,
      s"""{ ingestJob(id: "$jobId") { status documentsIngested snapshot { commitSha } } }""",
      "ingestJob"
    )

  private def upload(
      harness: ApiHarness,
      env: Env,
      ci: ViewerContext,
      repo: RepoFixture
  ): IO[String] = {
    val bytes = repo.indexBytes
    for {
      created <- graphql[Created](
                   env,
                   ci,
                   s"""mutation {
                      |  createIndexUpload(input: {
                      |    repo: { org: "$Org", name: "${repo.name}",
                      |            defaultBranch: "main" },
                      |    commitSha: "${repo.commitSha}", ref: "${repo.ref}", kind: ${repo.kind},
                      |    sizeBytes: ${bytes.size}, toolName: "scip-java", gheToken: "ghe-token"
                      |  }) { uploadId presignedPutUrl }
                      |}""".stripMargin,
                   "createIndexUpload"
                 )
      // What `curl --upload-file` does to the presigned URL, minus the HTTP: the in-memory
      // store's URL is `memory://<bucket>/<key>`, and the key is all finalize `stat`s.
      _        <- harness.objects.put(URI(created.presignedPutUrl).getPath.stripPrefix("/"), bytes)
      enqueued <-
        graphql[Enqueued](
          env,
          ci,
          s"""mutation { finalizeIndexUpload(uploadId: "${created.uploadId}") { id status } }""",
          "finalizeIndexUpload"
        )
    } yield enqueued.id
  }

  /** Runs the worker until the queue is empty. A job that fails is requeued with a
    * backoff measured in seconds, so it is not claimable again within this loop — the
    * loop terminates either way, and the failure shows up in the job's status.
    */
  private def drain(worker: IngestWorker[IO], claimed: Int): IO[Int] =
    worker.runOnce.flatMap(found => if found then drain(worker, claimed + 1) else IO.pure(claimed))

  // ---- GraphQL ----

  def graphql[A: Decoder](
      env: Env,
      viewer: ViewerContext,
      query: String,
      path: String*
  ): IO[A] =
    runZio(
      GraphQLApi.build(env).flatMap { api =>
        ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
          interpreter
            .provideEnvironment(ZEnvironment(viewer))
            .executeRequest(GraphQLRequest(query = Some(query)))
        }
      }
    ).flatMap { response =>
      if response.errors.nonEmpty then
        IO.raiseError(AssertionError(s"GraphQL errors: ${response.errors}\nfor query:\n$query"))
      else
        IO.fromEither(
          io.circe.parser
            .parse(response.data.toString)
            .flatMap(json => path.foldLeft[ACursor](json.hcursor)(_.downField(_)).as[A])
        )
    }

  def runZio[A](task: zio.Task[A]): IO[A] =
    IO.fromFuture(IO(Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))))

}
