package horizon.cli

import scala.concurrent.duration.FiniteDuration

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fs2.hashing.{HashAlgorithm, Hashing}
import fs2.io.file.{Files, Path}
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import org.http4s.circe.*
import org.http4s.client.Client
import org.http4s.headers.{Accept, Authorization, `Content-Length`}
import org.http4s.{AuthScheme, Credentials, Header, Headers, MediaType, Method, Request, Uri}
import org.typelevel.ci.CIString
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.{Histogram, Meter}
import org.typelevel.otel4s.trace.{Span, StatusCode, Tracer}

import horizon.scip.CrossBuild
import horizon.scip.index.{FillSummary, ScipMetadata, SourceTexts}
import horizon.telemetry.Correlation.Fields
import horizon.telemetry.{Log, LogContext}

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

  /** How the indexer's log lines and metrics name it. */
  def label: String = toString.toLowerCase(java.util.Locale.ROOT)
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

  /** The approved artifacts whose other builds have not been looked for (ADR 0052), as
    * `(group id, artifact id)`.
    */
  def unexpanded: F[List[(String, String)]]

  /** Says what the repositories have of an approved artifact: the name its builds share,
    * none for an artifact that is nobody's build, and those builds. Returns how many were
    * approved with it.
    */
  def expand(
      groupId: String,
      artifactId: String,
      base: Option[String],
      builds: List[String]
  ): F[Int]
}

object ArtifactIndexerApi {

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

  private val Unexpanded: String =
    "query { unexpandedArtifactApprovals { groupId artifactId } }"

  private val Expand: String =
    "mutation ($input: ExpandArtifactApprovalInput!) { expandArtifactApproval(input: $input) }"

  private final case class Approved(groupId: String, artifactId: String)
  private given Decoder[Approved] = Decoder.forProduct2("groupId", "artifactId")(Approved.apply)

  /** Each GraphQL request carries the current span of `tracer` as a W3C `traceparent`, so
    * that the API's span for it joins the indexer's job (ADR 0032). The presigned PUT does
    * not: it goes to object storage, which has no part in the trace and signed none of it.
    */
  def instance(
      client: Client[IO],
      endpoint: Uri,
      token: String,
      tracer: Tracer[IO] = Tracer.noop[IO]
  ): ArtifactIndexerApi[IO] =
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
                           "sizeBytes" -> size.asJson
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

      def unexpanded: IO[List[(String, String)]] =
        post[List[Approved]](Unexpanded, Json.obj(), "unexpandedArtifactApprovals")
          .map(_.map(approved => (approved.groupId, approved.artifactId)))

      def expand(
          groupId: String,
          artifactId: String,
          base: Option[String],
          builds: List[String]
      ): IO[Int] =
        post[Int](
          Expand,
          Json.obj(
            "input" -> Json.obj(
              "groupId"        -> groupId.asJson,
              "artifactId"     -> artifactId.asJson,
              "baseArtifactId" -> base.asJson,
              "builds"         -> builds.asJson
            )
          ),
          "expandArtifactApproval"
        )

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
        tracer.propagate(Map.empty[String, String]).flatMap { trace =>
          client
            .run(
              Request[IO](
                method = Method.POST,
                uri = endpoint,
                headers = Headers(
                  Authorization(Credentials.Token(AuthScheme.Bearer, token)),
                  Accept(MediaType.application.json)
                ).put(trace.toList.map((name, value) => Header.Raw(CIString(name), value)))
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
}

/** How one claimed job landed: uploaded as an ingest job, or reported to Horizon with an
  * outcome. What the indexer logs and measures it by (ADR 0032).
  */
enum ArtifactJobLanding(val label: String) {
  case Uploaded(ingestJobId: String) extends ArtifactJobLanding("uploaded")
  case Reported(outcome: ArtifactJobOutcome, detail: String)
      extends ArtifactJobLanding(outcome.label)
}

/** How scip-java's run over one artifact ended: `Errored` when it did not get as far as an
  * answer (a timeout, a missing file), which the job then retries.
  */
enum ArtifactBuildOutcome(val label: String) {
  case Built       extends ArtifactBuildOutcome("built")
  case Unsupported extends ArtifactBuildOutcome("unsupported")
  case Failed      extends ArtifactBuildOutcome("failed")
  case Errored     extends ArtifactBuildOutcome("error")
}

object ArtifactBuildOutcome {
  def of(result: Either[Throwable, Either[BuildFailure, BuiltIndex]]): ArtifactBuildOutcome =
    result match {
      case Right(Right(_))                          => Built
      case Right(Left(BuildFailure.Unsupported(_))) => Unsupported
      case Right(Left(BuildFailure.Failed(_)))      => Failed
      case Left(_)                                  => Errored
    }
}

/** The indexer's instruments (ADR 0032): how long a job takes, by how it landed, and how
  * long scip-java takes, which is most of it. Made once per process, since an instrument is
  * looked up by name each time it is created.
  */
trait ArtifactMetrics {
  def job(landing: ArtifactJobLanding, took: FiniteDuration): IO[Unit]
  def build(outcome: ArtifactBuildOutcome, took: FiniteDuration): IO[Unit]
}

object ArtifactMetrics {

  val noop: ArtifactMetrics = new ArtifactMetrics {
    override def job(landing: ArtifactJobLanding, took: FiniteDuration): IO[Unit]     = IO.unit
    override def build(outcome: ArtifactBuildOutcome, took: FiniteDuration): IO[Unit] = IO.unit
  }

  def instance(meter: Meter[IO]): IO[ArtifactMetrics] =
    (
      meter
        .histogram[Double]("horizon.artifact.job.duration")
        .withUnit("s")
        .withDescription("Time from claiming an artifact indexing job to landing it.")
        .create,
      meter
        .histogram[Double]("horizon.artifact.build.duration")
        .withUnit("s")
        .withDescription("Time scip-java takes to index one artifact.")
        .create
    ).mapN(Instance(_, _))

  private def seconds(took: FiniteDuration): Double = took.toNanos.toDouble / 1e9

  private final class Instance private[ArtifactMetrics] (
      jobs: Histogram[IO, Double],
      builds: Histogram[IO, Double]
  ) extends ArtifactMetrics {

    override def job(landing: ArtifactJobLanding, took: FiniteDuration): IO[Unit] =
      jobs.record(seconds(took), Attribute("horizon.artifact.outcome", landing.label))

    override def build(outcome: ArtifactBuildOutcome, took: FiniteDuration): IO[Unit] =
      builds.record(seconds(took), Attribute("horizon.artifact.build.outcome", outcome.label))
  }

  private object Instance {
    def apply(jobs: Histogram[IO, Double], builds: Histogram[IO, Double]): Instance =
      new Instance(jobs, builds)
  }
}

/** `horizon indexer` (ADR 0037): takes the versions of approved libraries off Horizon's
  * queue one at a time, fetches what each published, indexes it and uploads the index.
  *
  * It holds no state between jobs and none of Horizon's: a second indexer beside it, or
  * this one restarted in the middle of a job, changes nothing but how long the job takes.
  *
  * Each claimed job is one root span of `tracer`, `artifact.index`, with a child per stage
  * (`claim`, `fetch`, `build`, `fill`, `upload`, `fail`); the API's own span for each
  * request the job makes is a child of the stage that made it. Every line logged while it
  * runs carries its `claim_id`, `artifact` and `attempt`, and when it lands one summary
  * line is logged and `metrics` recorded (ADR 0032).
  */
final class ArtifactIndexer private (
    api: ArtifactIndexerApi[IO],
    source: ArtifactSource[IO],
    builder: ArtifactIndexBuilder[IO],
    context: LogContext,
    tracer: Tracer[IO],
    metrics: ArtifactMetrics
) {

  private val log: Log[IO] = Log.instance[IO]("horizon.cli.ArtifactIndexer", context.current)

  /** Works until the queue is empty. Returns how many jobs it took. */
  def drain: IO[Int] = {
    def loop(taken: Int): IO[Int] =
      next.flatMap(claimed => if claimed then loop(taken + 1) else IO.pure(taken))
    loop(0)
  }

  /** Works for as long as it runs, asking again every `interval` while there is nothing. */
  def forever(interval: FiniteDuration): IO[Nothing] =
    drain
      .handleErrorWith(error =>
        // Horizon is away, or the token stopped working. Neither is a job's fault, and
        // both may pass.
        log.warn(s"Could not ask for work: ${ArtifactIndexer.describe(error)}")
      )
      .productR(IO.sleep(interval))
      .foreverM

  /** Asks for one job and runs it. `true` iff there was one.
    *
    * The claim is asked outside any span: most claims find nothing, and a trace per poll
    * would bury the jobs. Once one is claimed, its span and its `claim` child are started
    * back at the moment it was asked for, so the trace still covers it whole. The claim's
    * request is therefore the one the API sees without a `traceparent`.
    */
  private def next: IO[Boolean] =
    for {
      _       <- expandApprovals
      asked   <- IO.realTime
      claimed <- api.claim
      got     <- IO.realTime
      _       <- claimed.traverse_(handle(_, asked, got))
    } yield claimed.isDefined

  /** An admin approves one artifact and means the library (ADR 0052). Before asking for
    * work, the indexer looks for the other builds of each newly approved artifact, the
    * same library for another Scala version or platform: it asks its repositories for the
    * artifacts of the group by the name the builds share, without any build's suffix, and
    * tells Horizon, which approves them with it. Their versions that indexed code uses
    * are then jobs like any other.
    *
    * An artifact whose repositories cannot be asked right now is left for the next round,
    * and holds up neither the others nor the queue.
    */
  private def expandApprovals: IO[Unit] =
    api.unexpanded.flatMap(_.traverse_ { (groupId, artifactId) =>
      val base = CrossBuild.baseOf(artifactId)
      base
        .traverse(shared => source.artifactIds(groupId, shared).map(CrossBuild.buildsOf(shared, _)))
        .flatMap(found => api.expand(groupId, artifactId, base, found.getOrElse(Nil)))
        .flatMap { approved =>
          IO.whenA(approved > 0)(
            log.info(
              s"Approved $approved other build(s) of $groupId:$artifactId, found under " +
                s"${base.getOrElse(artifactId)}"
            )
          )
        }
        .handleErrorWith(error =>
          log.warn(
            s"Could not look for the other builds of $groupId:$artifactId: " +
              ArtifactIndexer.describe(error)
          )
        )
    })

  /** One job, to an upload or to a reason. Whatever goes wrong that is not the artifact's
    * doing is reported as worth another try, so the job is not lost with this attempt.
    */
  private def handle(job: ArtifactJob, asked: FiniteDuration, got: FiniteDuration): IO[Unit] =
    tracer
      .spanBuilder("artifact.index")
      .root
      .withStartTimestamp(asked)
      .addAttributes(ArtifactIndexer.jobAttributes(job))
      .build
      .use { span =>
        context.scoped(ArtifactIndexer.jobFields(job)) {
          for {
            started <- IO.monotonic
            claim   <- tracer.spanBuilder("claim").withStartTimestamp(asked).build.startUnmanaged
            _       <- claim.end(got)
            _       <- log.info(s"Indexing ${job.coordinates.render} (attempt ${job.attempt})")
            landing <- index(job).handleErrorWith(error =>
                         span
                           .recordException(error)
                           .as(
                             ArtifactJobLanding
                               .Reported(ArtifactJobOutcome.RETRY, error.toString.take(2000))
                           )
                       )
            _ <- landing match {
                   case ArtifactJobLanding.Reported(outcome, detail) =>
                     report(job, outcome, detail)
                   case ArtifactJobLanding.Uploaded(_) => IO.unit
                 }
            took <- IO.monotonic.map(_ - started)
            _    <- land(job, span, landing, took)
          } yield ()
        }
      }

  /** Tells Horizon how the job ended. When that cannot be said, the lease runs out and the
    * job goes back to the queue by itself.
    */
  private def report(job: ArtifactJob, outcome: ArtifactJobOutcome, detail: String): IO[Unit] =
    tracer
      .span("fail", Attribute("horizon.artifact.outcome", outcome.label))
      .surround(api.fail(job, outcome, detail))
      .flatMap(held =>
        log
          .warn(s"The claim on ${job.coordinates.render} was no longer this indexer's")
          .unlessA(held)
      )
      .handleErrorWith(error =>
        log.warn(s"Could not report ${job.coordinates.render}: ${ArtifactIndexer.describe(error)}")
      )

  /** The job's one summary line, and its measurements. */
  private def land(
      job: ArtifactJob,
      span: Span[IO],
      landing: ArtifactJobLanding,
      took: FiniteDuration
  ): IO[Unit] = {
    val name  = job.coordinates.render
    val after = s"after ${took.toMillis} ms"
    val said  = landing match {
      case ArtifactJobLanding.Uploaded(ingestJob) =>
        // `job_id` is the ingest job's, as in the worker's lines about it, so a query for
        // one also finds the artifact job that made it.
        span.addAttribute(Attribute("horizon.artifact.ingest_job_id", ingestJob)) *>
          log
            .withFields(Map(Fields.JobId -> ingestJob))
            .info(s"Uploaded $name as ingest job $ingestJob $after")
      case ArtifactJobLanding.Reported(outcome, detail) =>
        val first = detail.linesIterator.nextOption().getOrElse("")
        span
          .setStatus(StatusCode.Error, first)
          .unlessA(outcome == ArtifactJobOutcome.UNSUPPORTED) *>
          log.warn(s"$name ${outcome.label} $after: $first")
    }
    span.addAttribute(Attribute("horizon.artifact.outcome", landing.label)) *>
      said *>
      metrics.job(landing, took)
  }

  private def index(job: ArtifactJob): IO[ArtifactJobLanding] = {
    def reported(outcome: ArtifactJobOutcome, detail: String): IO[ArtifactJobLanding] =
      IO.pure(ArtifactJobLanding.Reported(outcome, detail))
    tracer.span("fetch").surround(source.fetch(job.coordinates)).flatMap {
      case Left(FetchFailure.NotPublished(detail)) =>
        reported(ArtifactJobOutcome.UNSUPPORTED, detail)
      case Left(FetchFailure.Unreachable(detail)) =>
        reported(ArtifactJobOutcome.RETRY, detail)
      case Right(fetched) =>
        Files[IO].tempDirectory(None, "horizon-artifact-", None).use { work =>
          build(fetched, work).flatMap {
            case Left(BuildFailure.Unsupported(detail)) =>
              reported(ArtifactJobOutcome.UNSUPPORTED, detail)
            case Left(BuildFailure.Failed(detail)) =>
              reported(ArtifactJobOutcome.FAILED, detail)
            case Right(built) =>
              for {
                // A published artifact has no commit. Hashing the version together with both
                // jars gives a deterministic idempotency key that replaces on re-index while
                // keeping two versions with identical sources jars from colliding on
                // (repo_id, commit_sha).
                commit <-
                  ArtifactIndexer.commitSha(job.version, fetched.sources, fetched.binary.jar)
                sources <- CheckoutSources.directory(built.sourceRoot)
                landing <-
                  fill(built.index, sources).use { (filled, summary) =>
                    if summary.documents == 0 then
                      reported(
                        ArtifactJobOutcome.FAILED,
                        "scip-java produced an index with no documents"
                      )
                    else
                      IndexFill
                        .describe(summary)
                        .traverse_(line => log.warn(line.trim))
                        .whenA(summary.missing.nonEmpty || summary.refused.nonEmpty) *>
                        tracer
                          .span("upload")
                          .surround(api.upload(job, filled, commit))
                          .map(ArtifactJobLanding.Uploaded(_))
                  }
              } yield landing
          }
        }
    }
  }

  /** scip-java's run, timed whether it answers or fails. */
  private def build(fetched: FetchedArtifact, work: Path): IO[Either[BuildFailure, BuiltIndex]] =
    tracer.span("build").use { span =>
      builder.build(fetched, work).attempt.timed.flatMap { (took, result) =>
        val outcome = ArtifactBuildOutcome.of(result)
        span.addAttribute(Attribute("horizon.artifact.build.outcome", outcome.label)) *>
          metrics.build(outcome, took) *>
          IO.fromEither(result)
      }
    }

  /** [[IndexFill.filled]], its span covering the fill alone and not the upload that uses
    * the filled index.
    */
  private def fill(
      index: Path,
      sources: ScipMetadata => IO[SourceTexts[IO]]
  ): Resource[IO, (Path, FillSummary)] =
    Resource
      .make(
        tracer.span("fill").use { span =>
          IndexFill.filled(index, sources).allocated.flatTap { case ((_, summary), _) =>
            span.addAttributes(
              Attribute("horizon.artifact.documents", summary.documents.toLong),
              Attribute("horizon.artifact.missing_source_text", summary.missing.size.toLong)
            )
          }
        }
      )((_, release) => release)
      .map((filled, _) => filled)
}

object ArtifactIndexer {

  /** `context`, `tracer` and `metrics` are the role's own (ADR 0032); a test that looks at
    * none of them leaves them out.
    */
  def instance(
      api: ArtifactIndexerApi[IO],
      source: ArtifactSource[IO],
      builder: ArtifactIndexBuilder[IO],
      context: LogContext = LogContext.detached,
      tracer: Tracer[IO] = Tracer.noop[IO],
      metrics: ArtifactMetrics = ArtifactMetrics.noop
  ): ArtifactIndexer =
    new ArtifactIndexer(api, source, builder, context, tracer, metrics)

  private def jobFields(job: ArtifactJob): Map[String, String] =
    Map(
      Fields.ClaimId  -> job.claimId,
      Fields.Artifact -> job.coordinates.render,
      Fields.Attempt  -> job.attempt.toString
    )

  private def jobAttributes(job: ArtifactJob): List[Attribute[?]] =
    List(
      Attribute("horizon.artifact.claim_id", job.claimId),
      Attribute("horizon.artifact.group_id", job.groupId),
      Attribute("horizon.artifact.artifact_id", job.artifactId),
      Attribute("horizon.artifact.version", job.version),
      Attribute("horizon.artifact.attempt", job.attempt.toLong)
    )

  private def describe(error: Throwable): String =
    Option(error.getMessage).filter(_.nonEmpty).getOrElse(error.getClass.getName)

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
