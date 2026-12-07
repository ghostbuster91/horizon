package horizon.cli

import scala.concurrent.duration.FiniteDuration

import cats.effect.IO
import cats.effect.std.Console
import cats.syntax.all.*
import fs2.hashing.{HashAlgorithm, Hashing}
import fs2.io.file.{Files, Path}
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import org.http4s.circe.*
import org.http4s.client.Client
import org.http4s.headers.{Accept, Authorization, `Content-Length`}
import org.http4s.{AuthScheme, Credentials, Headers, MediaType, Method, Request, Uri}

/** A job the indexer holds (ADR 0037). `claimId` is what it uploads and reports under. */
final case class ArtifactJob(
    claimId: String,
    groupId: String,
    artifactId: String,
    version: String,
    attempt: Int
) {
  def coordinates: MavenCoordinates = MavenCoordinates(groupId, artifactId, version)
}

/** How a job ended when not in an upload, in the API's words. */
enum ArtifactJobOutcome {
  case RETRY, FAILED, UNSUPPORTED
}

/** Horizon, as an artifact indexer talks to it: nothing but the four fields its token
  * opens.
  */
trait ArtifactIndexerApi[F[_]] {

  /** The next job, or `None` when nothing is waiting. */
  def claim: F[Option[ArtifactJob]]

  /** Uploads `index` as the job's result and hands it to ingest. Returns the ingest job. */
  def upload(job: ArtifactJob, index: Path, commitSha: String): F[String]

  /** `false` when the claim is no longer this indexer's. */
  def fail(job: ArtifactJob, outcome: ArtifactJobOutcome, detail: String): F[Boolean]
}

object ArtifactIndexerApi {

  val ToolName: String = "scip-java"

  private given Decoder[ArtifactJob] =
    Decoder.forProduct5("claimId", "groupId", "artifactId", "version", "attempt")(ArtifactJob.apply)

  private final case class Created(uploadId: String, presignedPutUrl: String)
  private given Decoder[Created] =
    Decoder.forProduct2("uploadId", "presignedPutUrl")(Created.apply)

  private val Claim: String =
    "mutation { claimArtifactIndex { claimId groupId artifactId version attempt } }"

  private val Create: String =
    """mutation ($input: CreateArtifactIndexUploadInput!) {
      |  createArtifactIndexUpload(input: $input) { uploadId presignedPutUrl }
      |}""".stripMargin

  private val Finalize: String =
    """mutation ($claimId: String!) {
      |  finalizeArtifactIndexUpload(claimId: $claimId) { ingestJobId }
      |}""".stripMargin

  private val Fail: String =
    "mutation ($input: ArtifactIndexFailureInput!) { failArtifactIndex(input: $input) }"

  def instance(client: Client[IO], endpoint: Uri, token: String): ArtifactIndexerApi[IO] =
    new ArtifactIndexerApi[IO] {

      def claim: IO[Option[ArtifactJob]] =
        post[Option[ArtifactJob]](Claim, Json.obj(), "claimArtifactIndex")

      def upload(job: ArtifactJob, index: Path, commitSha: String): IO[String] =
        for {
          size    <- Files[IO].size(index)
          created <- post[Created](
                       Create,
                       Json.obj(
                         "input" -> Json.obj(
                           "claimId"   -> job.claimId.asJson,
                           "commitSha" -> commitSha.asJson,
                           "sizeBytes" -> size.asJson,
                           "toolName"  -> ToolName.asJson
                         )
                       ),
                       "createArtifactIndexUpload"
                     )
          target <- IO.fromEither(Uri.fromString(created.presignedPutUrl))
          _      <- put(target, index, size)
          job    <- post[Json](
                   Finalize,
                   Json.obj("claimId" -> job.claimId.asJson),
                   "finalizeArtifactIndexUpload"
                 )
          id <- IO.fromEither(job.hcursor.get[String]("ingestJobId"))
        } yield id

      def fail(job: ArtifactJob, outcome: ArtifactJobOutcome, detail: String): IO[Boolean] =
        post[Boolean](
          Fail,
          Json.obj(
            "input" -> Json.obj(
              "claimId" -> job.claimId.asJson,
              "outcome" -> outcome.toString.asJson,
              "detail"  -> detail.asJson
            )
          ),
          "failArtifactIndex"
        )

      private def put(target: Uri, index: Path, size: Long): IO[Unit] =
        client
          .run(
            Request[IO](
              method = Method.PUT,
              uri = target,
              headers = Headers(`Content-Length`(size)),
              body = Files[IO].readAll(index)
            )
          )
          .use { response =>
            response.bodyText.compile.string.flatMap { body =>
              IO.raiseUnless(response.status.isSuccess)(
                CliException(s"the upload was refused (${response.status.code}): ${body.take(300)}")
              )
            }
          }

      private def post[A: Decoder](query: String, variables: Json, field: String): IO[A] =
        client
          .run(
            Request[IO](
              method = Method.POST,
              uri = endpoint,
              headers = Headers(
                Authorization(Credentials.Token(AuthScheme.Bearer, token)),
                Accept(MediaType.application.json)
              )
            ).withEntity(Json.obj("query" -> query.asJson, "variables" -> variables))
          )
          .use { response =>
            if !response.status.isSuccess then
              response.bodyText.compile.string.flatMap(body =>
                IO.raiseError(
                  CliException(s"Horizon answered ${response.status.code}: ${body.take(300)}")
                )
              )
            else
              response.asJson.flatMap { json =>
                val errors = json.hcursor
                  .downField("errors")
                  .as[List[Json]]
                  .getOrElse(Nil)
                  .flatMap(_.hcursor.get[String]("message").toOption)
                if errors.nonEmpty then IO.raiseError(CliException(errors.mkString("; ")))
                else
                  IO.fromEither(
                    json.hcursor
                      .downField("data")
                      .downField(field)
                      .as[A]
                      .leftMap(error =>
                        CliException(s"unexpected answer for $field: ${error.getMessage}")
                      )
                  )
              }
          }
    }
}

/** `horizon indexer` (ADR 0037): takes the versions of approved libraries off Horizon's
  * queue one at a time, fetches what each published, indexes it and uploads the index.
  *
  * It holds no state between jobs and none of Horizon's: a second indexer beside it, or
  * this one restarted in the middle of a job, changes nothing but how long the job takes.
  */
final class ArtifactIndexer private (
    api: ArtifactIndexerApi[IO],
    source: ArtifactSource[IO],
    builder: ArtifactIndexBuilder[IO],
    console: Console[IO]
) {

  /** Works until the queue is empty. Returns how many jobs it took. */
  def drain: IO[Int] = {
    def loop(taken: Int): IO[Int] =
      api.claim.flatMap {
        case None      => IO.pure(taken)
        case Some(job) => handle(job) *> loop(taken + 1)
      }
    loop(0)
  }

  /** Works for as long as it runs, asking again every `interval` while there is nothing. */
  def forever(interval: FiniteDuration): IO[Nothing] =
    drain
      .handleErrorWith(error =>
        // Horizon is away, or the token stopped working. Neither is a job's fault, and
        // both may pass.
        console.errorln(s"could not ask for work: ${error.getMessage}")
      )
      .productR(IO.sleep(interval))
      .foreverM

  /** One job, to an upload or to a reason. Whatever goes wrong that is not the artifact's
    * doing is reported as worth another try, so the job is not lost with this attempt.
    */
  private def handle(job: ArtifactJob): IO[Unit] = {
    val name = job.coordinates.render
    console.println(s"indexing $name (attempt ${job.attempt})") *>
      index(job)
        .handleError(error => Left(ArtifactJobOutcome.RETRY -> error.toString.take(2000)))
        .flatMap {
          case Right(ingestJob) =>
            console.println(s"uploaded $name as ingest job $ingestJob")
          case Left((outcome, detail)) =>
            console.errorln(
              s"$name: ${outcome.toString.toLowerCase}: ${detail.linesIterator.take(1).mkString}"
            ) *>
              api
                .fail(job, outcome, detail)
                .void
                .handleErrorWith(error =>
                  // The lease will run out and the job go back to the queue by itself.
                  console.errorln(s"could not report $name: ${error.getMessage}")
                )
        }
  }

  private def index(job: ArtifactJob): IO[Either[(ArtifactJobOutcome, String), String]] =
    source.fetch(job.coordinates).flatMap {
      case Left(FetchFailure.NotPublished(detail)) =>
        IO.pure(Left(ArtifactJobOutcome.UNSUPPORTED -> detail))
      case Left(FetchFailure.Unreachable(detail)) =>
        IO.pure(Left(ArtifactJobOutcome.RETRY -> detail))
      case Right(fetched) =>
        Files[IO].tempDirectory(None, "horizon-artifact-", None).use { work =>
          builder.build(fetched, work).flatMap {
            case Left(BuildFailure.Unsupported(detail)) =>
              IO.pure(Left(ArtifactJobOutcome.UNSUPPORTED -> detail))
            case Left(BuildFailure.Failed(detail)) =>
              IO.pure(Left(ArtifactJobOutcome.FAILED -> detail))
            case Right(built) =>
              for {
                // A published artifact has no commit. Hashing the version together with both
                // jars gives a deterministic idempotency key that replaces on re-index while
                // keeping two versions with identical sources jars from colliding on
                // (repo_id, commit_sha, tool_name).
                commit <-
                  ArtifactIndexer.commitSha(job.version, fetched.sources, fetched.binary.jar)
                sources <- CheckoutSources.directory(built.sourceRoot)
                outcome <-
                  IndexFill
                    .filled(built.index, sources)
                    .use { (filled, summary) =>
                      if summary.documents == 0 then
                        IO.pure(
                          Left(
                            ArtifactJobOutcome.FAILED ->
                              "scip-java produced an index with no documents"
                          )
                        )
                      else
                        IndexFill
                          .describe(summary)
                          .traverse_(line => console.errorln(s"${job.coordinates.render}: $line"))
                          .whenA(summary.missing.nonEmpty || summary.refused.nonEmpty) *>
                          api.upload(job, filled, commit).map(Right(_))
                    }
              } yield outcome
          }
        }
    }
}

object ArtifactIndexer {

  def instance(
      api: ArtifactIndexerApi[IO],
      source: ArtifactSource[IO],
      builder: ArtifactIndexBuilder[IO],
      console: Console[IO] = Console[IO]
  ): ArtifactIndexer =
    new ArtifactIndexer(api, source, builder, console)

  /** Deterministic 64-char SHA-256 over the version and both jars. */
  private[cli] def commitSha(version: String, sources: Option[Path], binary: Path): IO[String] = {
    val sep   = fs2.Stream.emit(0.toByte)
    val bytes =
      fs2.Stream.emits(version.getBytes(java.nio.charset.StandardCharsets.UTF_8)) ++
        sep ++
        sources.fold(fs2.Stream.empty)(Files[IO].readAll(_)) ++
        sep ++
        Files[IO].readAll(binary)
    bytes
      .through(Hashing[IO].hash(HashAlgorithm.SHA256))
      .compile
      .lastOrError
      .map(_.bytes.toByteVector.toHex)
  }
}
