package horizon.cli

import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import fs2.io.file.{Files, Path}
import io.circe.Json
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.`export`.{SimpleSpanProcessor, SpanExporter}
import io.opentelemetry.sdk.trace.data.SpanData
import org.http4s.circe.*
import org.http4s.client.Client
import org.http4s.{HttpApp, Method, Response, Status, Uri}
import org.slf4j.LoggerFactory
import org.typelevel.ci.CIString
import org.typelevel.otel4s.oteljava.OtelJava
import org.typelevel.otel4s.trace.{SpanContext, Tracer}
import weaver.SimpleIOSuite

import horizon.api.CrossRepoFixture.{Mention, RepoFixture, SourceFile}
import horizon.api.GqlSnapshotKind
import horizon.telemetry.LogContext

/** What the artifact indexer tells Horizon about each way a job can end, with Horizon,
  * the Maven repository and scip-java all stood in for.
  */
object ArtifactIndexerSuite extends SimpleIOSuite {

  private val job = ArtifactJob("claim-1", "com.acme", "lib", "1.0.0", attempt = 1)

  private enum Told {
    case Uploaded(commitSha: String, bytes: Long)
    case Failed(outcome: ArtifactJobOutcome, detail: String)
  }

  /** One job in the queue, and a record of what was said about it. */
  private def horizon(told: Ref[IO, List[Told]], queue: Ref[IO, List[ArtifactJob]]) =
    new ArtifactIndexerApi[IO] {
      def claim: IO[Option[ArtifactJob]]                                       = queue.modify(jobs => (jobs.drop(1), jobs.headOption))
      def upload(job: ArtifactJob, index: Path, commitSha: String): IO[String] =
        Files[IO].size(index).flatMap { bytes =>
          told.update(_ :+ Told.Uploaded(commitSha, bytes)).as("ingest-7")
        }
      def fail(job: ArtifactJob, outcome: ArtifactJobOutcome, detail: String): IO[Boolean] =
        told.update(_ :+ Told.Failed(outcome, detail)).as(true)
      def unexpanded: IO[List[(String, String)]]                                            = IO.pure(Nil)
      def expand(g: String, a: String, base: Option[String], builds: List[String]): IO[Int] =
        IO.pure(0)
    }

  private def withJars[A](use: (Path, Path) => IO[A]): IO[A] =
    Files[IO].tempDirectory.use { dir =>
      val sources = dir / "lib-sources.jar"
      val binary  = dir / "lib.jar"
      fs2.Stream.emit("abc").through(Files[IO].writeUtf8(sources)).compile.drain *>
        fs2.Stream.emit("bin").through(Files[IO].writeUtf8(binary)).compile.drain *>
        use(sources, binary)
    }

  private def publishing(result: Either[FetchFailure, FetchedArtifact]) =
    new ArtifactSource[IO] {
      def fetch(coordinates: MavenCoordinates): IO[Either[FetchFailure, FetchedArtifact]] =
        IO.pure(result)
      def artifactIds(groupId: String, prefix: String): IO[List[String]] = IO.pure(Nil)
    }

  private def fetched(
      sources: Path,
      binary: Path,
      coords: MavenCoordinates = job.coordinates
  ): FetchedArtifact =
    FetchedArtifact(
      ResolvedJar(coords, binary),
      Some(sources),
      Nil
    )

  private def building(result: Path => IO[Either[BuildFailure, BuiltIndex]]) =
    new ArtifactIndexBuilder[IO] {
      def build(artifact: FetchedArtifact, work: Path): IO[Either[BuildFailure, BuiltIndex]] =
        result(work)
    }

  /** A real index of one file, its text embedded, as the cross-repository fixture makes them. */
  private val index = RepoFixture(
    "lib",
    "0" * 40,
    "refs/tags/1.0.0",
    GqlSnapshotKind.RELEASE,
    List(
      SourceFile(
        "com/acme/Lib.java",
        "package com.acme;\n\npublic class Lib {}\n",
        List(
          Mention(
            2,
            "Lib",
            "scip-java maven maven/com.acme/lib 1.0.0 com/acme/Lib#",
            isDefinition = true
          )
        )
      )
    )
  ).indexBytes

  private val zeroDocIndex = RepoFixture(
    "lib",
    "0" * 40,
    "refs/tags/1.0.0",
    GqlSnapshotKind.RELEASE,
    Nil
  ).indexBytes

  private def indexWith(
      bytes: scodec.bits.ByteVector
  )(work: Path): IO[Either[BuildFailure, BuiltIndex]] = {
    val root = work / "src"
    Files[IO].createDirectories(root) *>
      fs2.Stream
        .chunk(fs2.Chunk.byteVector(bytes))
        .through(Files[IO].writeAll(work / "index.scip"))
        .compile
        .drain
        .as(Right(BuiltIndex(work / "index.scip", root)))
  }

  private def run(
      source: ArtifactSource[IO],
      builder: ArtifactIndexBuilder[IO],
      jobs: List[ArtifactJob] = List(job)
  ): IO[(Int, List[Told])] =
    for {
      told  <- Ref.of[IO, List[Told]](Nil)
      queue <- Ref.of[IO, List[ArtifactJob]](jobs)
      taken <- ArtifactIndexer.instance(horizon(told, queue), source, builder).drain
      said  <- told.get
    } yield (taken, said)

  // ADR 0052: approving an artifact approves its other builds.

  test("before asking for work, the indexer finds the other builds of each new approval") {
    // The repository is asked by the name the builds share, with no build's suffix, and
    // lists more than builds of this library.
    val published = Map(
      ("org.typelevel", "cats-core") -> List(
        "cats-core_2.13",
        "cats-core_3",
        "cats-core_sjs1_3",
        "cats-core_native0.5_3",
        "cats-core-laws_3"
      )
    )
    for {
      asked    <- Ref.of[IO, List[(String, String)]](Nil)
      expanded <- Ref.of[IO, List[(String, Option[String], List[String])]](Nil)
      told     <- Ref.of[IO, List[Told]](Nil)
      queue    <- Ref.of[IO, List[ArtifactJob]](Nil)
      inner     = horizon(told, queue)
      api       = new ArtifactIndexerApi[IO] {
              def claim: IO[Option[ArtifactJob]]                                       = inner.claim
              def upload(job: ArtifactJob, index: Path, commitSha: String): IO[String] =
                inner.upload(job, index, commitSha)
              def fail(job: ArtifactJob, o: ArtifactJobOutcome, d: String): IO[Boolean] =
                inner.fail(job, o, d)
              def unexpanded: IO[List[(String, String)]] =
                IO.pure(
                  List(
                    "org.typelevel"    -> "cats-core_3",
                    "com.google.guava" -> "guava",
                    "org.unreachable"  -> "lib_3"
                  )
                )
              def expand(g: String, a: String, b: Option[String], l: List[String]): IO[Int] =
                expanded.update(_ :+ ((a, b, l))).as(l.size - 1)
            }
      source = new ArtifactSource[IO] {
                 def fetch(c: MavenCoordinates): IO[Either[FetchFailure, FetchedArtifact]] =
                   IO.pure(Left(FetchFailure.NotPublished("not asked in this test")))
                 def artifactIds(groupId: String, prefix: String): IO[List[String]] =
                   asked.update(_ :+ (groupId -> prefix)) *>
                     IO.raiseWhen(groupId == "org.unreachable")(RuntimeException("timed out")) *>
                     IO.pure(published.getOrElse((groupId, prefix), Nil))
               }
      unused = new ArtifactIndexBuilder[IO] {
                 def build(a: FetchedArtifact, work: Path): IO[Either[BuildFailure, BuiltIndex]] =
                   IO.raiseError(IllegalStateException("there is no job to build"))
               }
      taken <- ArtifactIndexer.instance(api, source, unused).drain
      asks  <- asked.get
      said  <- expanded.get
    } yield expect.all(
      taken == 0,
      // A Java library is nobody's build: nothing to ask the repository.
      asks == List("org.typelevel" -> "cats-core", "org.unreachable" -> "lib"),
      said == List(
        (
          "cats-core_3",
          Some("cats-core"),
          List("cats-core_2.13", "cats-core_3", "cats-core_native0.5_3", "cats-core_sjs1_3")
        ),
        ("guava", None, Nil)
        // And the one whose repository could not be asked is left for the next round.
      )
    )
  }

  test("an index is uploaded under a deterministic version-scoped SHA-256 of the jars") {
    withJars { (sources, binary) =>
      for {
        expected   <- ArtifactIndexer.commitSha("1.0.0", Some(sources), binary)
        otherVer   <- ArtifactIndexer.commitSha("1.0.1", Some(sources), binary)
        (taken, s) <- run(publishing(Right(fetched(sources, binary))), building(indexWith(index)))
      } yield expect.all(
        taken == 1,
        expected.length == 64,
        expected != otherVer,
        s == List(Told.Uploaded(expected, index.size))
      )
    }
  }

  test("an index with zero documents is reported as failed rather than uploaded") {
    withJars { (sources, binary) =>
      run(publishing(Right(fetched(sources, binary))), building(indexWith(zeroDocIndex))).map {
        (taken, said) =>
          expect.all(
            taken == 1,
            said.collect { case Told.Failed(ArtifactJobOutcome.FAILED, detail) =>
              detail.contains("no documents")
            } == List(true)
          )
      }
    }
  }

  test(
    "a library no repository publishes is unsupported, and one that could not be reached is retried"
  ) {
    for {
      absent <-
        run(publishing(Left(FetchFailure.NotPublished("not public"))), building(indexWith(index)))
      offline <-
        run(publishing(Left(FetchFailure.Unreachable("timed out"))), building(indexWith(index)))
    } yield expect.all(
      absent._2 == List(Told.Failed(ArtifactJobOutcome.UNSUPPORTED, "not public")),
      offline._2 == List(Told.Failed(ArtifactJobOutcome.RETRY, "timed out"))
    )
  }

  test("what scip-java could not index is a failure, with what it said") {
    withJars { (sources, binary) =>
      for {
        scala2 <- run(
                    publishing(Right(fetched(sources, binary))),
                    building(_ => IO.pure(Left(BuildFailure.Unsupported("a Scala 2 library"))))
                  )
        broken <- run(
                    publishing(Right(fetched(sources, binary))),
                    building(_ => IO.pure(Left(BuildFailure.Failed("javac exited with code 1"))))
                  )
      } yield expect.all(
        scala2._2 == List(Told.Failed(ArtifactJobOutcome.UNSUPPORTED, "a Scala 2 library")),
        broken._2 == List(Told.Failed(ArtifactJobOutcome.FAILED, "javac exited with code 1"))
      )
    }
  }

  test("anything else that goes wrong is worth another try, and the indexer goes on") {
    withJars { (sources, binary) =>
      run(
        publishing(Right(fetched(sources, binary))),
        building(_ => IO.raiseError(java.io.IOException("No space left on device")))
      ).map { (taken, said) =>
        expect.all(
          taken == 1,
          said.collect { case Told.Failed(outcome, detail) =>
            (outcome, detail.contains("No space left"))
          } ==
            List((ArtifactJobOutcome.RETRY, true))
        )
      }
    }
  }

  /** What the indexer measured over one job: each landing, then each build, by label. */
  private def measured(
      source: ArtifactSource[IO],
      builder: ArtifactIndexBuilder[IO]
  ): IO[(List[String], List[String])] =
    for {
      told   <- Ref.of[IO, List[Told]](Nil)
      queue  <- Ref.of[IO, List[ArtifactJob]](List(job))
      landed <- Ref.of[IO, List[String]](Nil)
      builds <- Ref.of[IO, List[String]](Nil)
      metrics = new ArtifactMetrics {
                  def job(landing: ArtifactJobLanding, took: FiniteDuration): IO[Unit] =
                    landed.update(_ :+ landing.label)
                  def build(outcome: ArtifactBuildOutcome, took: FiniteDuration): IO[Unit] =
                    builds.update(_ :+ outcome.label)
                }
      _ <- ArtifactIndexer
             .instance(horizon(told, queue), source, builder, metrics = metrics)
             .drain
      jobs    <- landed.get
      scipRun <- builds.get
    } yield (jobs, scipRun)

  test("every job is measured by how it landed, and scip-java's run by how it ended") {
    withJars { (sources, binary) =>
      val published = publishing(Right(fetched(sources, binary)))
      for {
        uploaded    <- measured(published, building(indexWith(index)))
        broken      <- measured(published, building(_ => IO.pure(Left(BuildFailure.Failed("x")))))
        errored     <- measured(published, building(_ => IO.raiseError(java.io.IOException("x"))))
        unsupported <- measured(
                         publishing(Left(FetchFailure.NotPublished("x"))),
                         building(indexWith(index))
                       )
      } yield expect.all(
        uploaded == (List("uploaded"), List("built")),
        broken == (List("failed"), List("failed")),
        errored == (List("retry"), List("error")),
        unsupported == (List("unsupported"), Nil)
      )
    }
  }

  /** Every span `tracer` ends, kept as the SDK would export it. */
  private final class Kept extends SpanExporter {
    private val spans                                                                   = ConcurrentLinkedQueue[SpanData]()
    def all: IO[List[SpanData]]                                                         = IO(spans.asScala.toList)
    override def `export`(batch: java.util.Collection[SpanData]): CompletableResultCode = {
      spans.addAll(batch)
      CompletableResultCode.ofSuccess()
    }
    override def flush(): CompletableResultCode    = CompletableResultCode.ofSuccess()
    override def shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
  }

  /** The SDK as `HORIZON_OTEL_ENABLED=true` starts it, but exporting into memory. */
  private val tracing: Resource[IO, (Tracer[IO], Kept)] =
    Resource.eval(IO(Kept())).flatMap { kept =>
      OtelJava
        .resource[IO](
          IO(
            OpenTelemetrySdk
              .builder()
              .setTracerProvider(
                SdkTracerProvider
                  .builder()
                  .addSpanProcessor(SimpleSpanProcessor.create(kept))
                  .build()
              )
              .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
              .build()
          )
        )
        .evalMap(_.tracerProvider.get("test"))
        .map(_ -> kept)
    }

  /** logback, once SLF4J has started: the suite's tests run together, and one that asks
    * while another is starting SLF4J is handed a stand-in factory.
    */
  private def logback: IO[LoggerContext] =
    IO(LoggerFactory.getILoggerFactory).flatMap {
      case context: LoggerContext => IO.pure(context)
      case _                      => IO.sleep(10.millis) *> logback
    }

  /** The lines the indexer writes while `io` runs. */
  private def logged[A](io: IO[A]): IO[(A, List[ILoggingEvent])] =
    Resource
      .make(logback.map { context =>
        val logger   = context.getLogger("horizon.cli.ArtifactIndexer")
        val appender = ListAppender[ILoggingEvent]()
        appender.setContext(context)
        appender.start()
        logger.addAppender(appender)
        (logger, appender)
      }) { case (logger, appender) => IO(logger.detachAppender(appender)).void }
      .use { case (_, appender) => io.map(a => (a, appender.list.asScala.toList)) }

  test("a job is one trace, its stages children of its span, and every line it logs names both") {
    val traced = job.copy(claimId = "claim-traced")
    tracing.use { (tracer, kept) =>
      withJars { (sources, binary) =>
        for {
          told     <- Ref.of[IO, List[Told]](Nil)
          queue    <- Ref.of[IO, List[ArtifactJob]](List(traced))
          uploadIn <- Ref.of[IO, Option[SpanContext]](None)
          inner     = horizon(told, queue)
          api       = new ArtifactIndexerApi[IO] {
                  def claim: IO[Option[ArtifactJob]]                                       = inner.claim
                  def upload(job: ArtifactJob, index: Path, commitSha: String): IO[String] =
                    tracer.currentSpanContext.flatMap(uploadIn.set) *>
                      inner.upload(job, index, commitSha)
                  def fail(job: ArtifactJob, o: ArtifactJobOutcome, d: String): IO[Boolean] =
                    inner.fail(job, o, d)
                  def unexpanded: IO[List[(String, String)]]                                    = inner.unexpanded
                  def expand(g: String, a: String, b: Option[String], l: List[String]): IO[Int] =
                    inner.expand(g, a, b, l)
                }
          context    <- LogContext.instance(tracer)
          (_, lines) <- logged(
                          ArtifactIndexer
                            .instance(
                              api,
                              publishing(Right(fetched(sources, binary))),
                              building(indexWith(index)),
                              context,
                              tracer
                            )
                            .drain
                        )
          spans   <- kept.all
          current <- uploadIn.get
        } yield {
          val root     = spans.filter(_.getName == "artifact.index")
          val trace    = root.map(_.getTraceId)
          val children = spans.filterNot(_.getName == "artifact.index")
          val upload   = children.find(_.getName == "upload")
          val mine     = lines.filter(_.getMDCPropertyMap.get("claim_id") == "claim-traced")
          val mdc      = mine.map(_.getMDCPropertyMap.asScala.toMap)
          expect.all(
            root.size == 1,
            root.forall(!_.getParentSpanContext.isValid),
            root.map(_.getAttributes.get(AttributeKey.stringKey("horizon.artifact.outcome"))) ==
              List("uploaded"),
            root.map(_.getAttributes.get(AttributeKey.stringKey("horizon.artifact.claim_id"))) ==
              List("claim-traced"),
            children.map(_.getName).toSet == Set("claim", "fetch", "build", "fill", "upload"),
            children.forall(span =>
              root.map(_.getSpanId) == List(span.getParentSpanId) &&
                trace == List(span.getTraceId)
            ),
            current.map(_.spanIdHex) == upload.map(_.getSpanId),
            mine.nonEmpty,
            mdc.forall(fields =>
              trace == fields.get("trace_id").toList &&
                fields.get("span_id").nonEmpty &&
                fields.get("artifact").contains("com.acme:lib:1.0.0")
            ),
            mine
              .filter(_.getFormattedMessage.startsWith("Uploaded"))
              .map(_.getMDCPropertyMap.get("job_id")) == List("ingest-7")
          )
        }
      }
    }
  }

  test(
    "Horizon's GraphQL requests carry the current span, and the PUT to object storage does not"
  ) {
    val traceparent = CIString("traceparent")
    tracing.use { (tracer, _) =>
      Files[IO].tempFile.use { index =>
        for {
          _    <- fs2.Stream.emit("index").through(Files[IO].writeUtf8(index)).compile.drain
          seen <- Ref.of[IO, List[(Method, Option[String])]](Nil)
          app   = HttpApp[IO] { request =>
                  val answer =
                    if request.method == Method.PUT then IO.pure(Json.obj())
                    else
                      request.as[String].map { body =>
                        if body.contains("claimArtifactIndex") then
                          Json.obj("claimArtifactIndex" -> Json.Null)
                        else if body.contains("createArtifactIndexUpload") then
                          Json.obj(
                            "createArtifactIndexUpload" -> Json.obj(
                              "uploadId"        -> Json.fromString("u-1"),
                              "presignedPutUrl" -> Json.fromString("http://store.test/put")
                            )
                          )
                        else
                          Json.obj(
                            "finalizeArtifactIndexUpload" -> Json.obj(
                              "ingestJobId" -> Json.fromString("7")
                            )
                          )
                      }
                  seen.update(
                    _ :+ (request.method, request.headers.get(traceparent).map(_.head.value))
                  ) *>
                    answer.map(data => Response[IO](Status.Ok).withEntity(Json.obj("data" -> data)))
                }
          api = ArtifactIndexerApi.instance(
                  Client.fromHttpApp(app),
                  Uri.unsafeFromString("http://horizon.test/api/graphql"),
                  "token",
                  tracer
                )
          claimed <- api.claim
          span    <-
            tracer.span("upload").use(span => api.upload(job, index, "c" * 64).as(span.context))
          sent <- seen.get
        } yield {
          val joined = s"00-${span.traceIdHex}-${span.spanIdHex}-${span.traceFlags.toHex}"
          expect.all(
            claimed.isEmpty,
            sent == List(
              Method.POST -> None,
              Method.POST -> Some(joined),
              Method.PUT  -> None,
              Method.POST -> Some(joined)
            )
          )
        }
      }
    }
  }
}
