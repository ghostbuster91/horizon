package horizon.api.http

import java.util.UUID
import java.util.concurrent.TimeUnit

import cats.data.Kleisli
import cats.effect.IO
import org.http4s.{Header, HttpApp, Request, Response}
import org.typelevel.ci.CIString
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.{Histogram, Meter}
import org.typelevel.otel4s.trace.{Span, SpanKind, StatusCode}
import zio.interop.catz.*
import zio.{Clock, Exit, LogAnnotation, Task, ZIO}

import horizon.api.Bridge
import horizon.telemetry.{Correlation, Log, LogContext}

/** Every HTTP request the API answers, named, logged, traced and measured (ADR 0032).
  *
  *   - Named: the caller's `X-Request-Id` if it is plain enough to log, else a new one, sent
  *     back on the response either way.
  *   - Traced: one server span, joining the caller's trace when it sends a W3C
  *     `traceparent`. Its ids and the request id are the request's ZIO log annotations, so
  *     every line logged while it is answered names it, and [[Bridge.task]] carries them
  *     into the `IO` a resolver runs.
  *   - Logged: one line once it is answered — method, path, status, time. The path only:
  *     `/callback`'s query holds an OAuth code. Probes (`/healthz`, `/readyz`) at debug,
  *     since an orchestrator asks every few seconds.
  *   - Measured: `http.server.request.duration`, by method, route and status. By route, not
  *     path, so a scan of made-up paths does not make a series per path.
  */
final class RequestTelemetry private (duration: Histogram[IO, Double]) {

  private val log: Log[Task] = Log.instance[Task]("horizon.api.http.Requests", ZIO.logAnnotations)

  def wrap(app: HttpApp[Task])(using runner: Bridge.Runner): HttpApp[Task] =
    Kleisli { (request: Request[Task]) =>
      val route = RequestTelemetry.routeOf(request.uri.path.renderString)
      // Uninterruptible but for answering the request, so a span once started is ended.
      ZIO.uninterruptibleMask { restore =>
        for {
          started <- Clock.nanoTime
          id      <- Correlation
                  .accepted(request.headers.get(RequestTelemetry.RequestIdHeader).map(_.head.value))
                  .fold(ZIO.succeed(UUID.randomUUID.toString))(ZIO.succeed(_))
          span     <- Bridge.task(start(request, route))
          fields    = Map(Correlation.Fields.RequestId -> id) ++ LogContext.spanFields(span.context)
          annotate  = ZIO.logAnnotate(fields.map(LogAnnotation(_, _)).toSet)
          response <- restore(annotate(app.run(request))).onExit(exit =>
                        annotate(finish(request, route, span, started, exit)).ignore
                      )
        } yield response.putHeaders(Header.Raw(RequestTelemetry.RequestIdHeader, id))
      }
    }

  private def start(request: Request[Task], route: String)(using
      runner: Bridge.Runner
  ): IO[Span[IO]] = {
    val carrier = request.headers.headers.map(h => h.name.toString.toLowerCase -> h.value).toMap
    runner.tracer.joinOrRoot(carrier)(
      runner.tracer
        .spanBuilder(s"${request.method.name} $route")
        .withSpanKind(SpanKind.Server)
        .addAttributes(
          Attribute("http.request.method", request.method.name),
          Attribute("http.route", route),
          Attribute("url.path", request.uri.path.renderString)
        )
        .build
        .startUnmanaged
    )
  }

  private def finish(
      request: Request[Task],
      route: String,
      span: Span[IO],
      started: Long,
      exit: Exit[Throwable, Response[Task]]
  )(using runner: Bridge.Runner): Task[Unit] = {
    val status = exit match {
      case Exit.Success(response) => response.status.code
      case Exit.Failure(_)        => 500
    }
    for {
      ended <- Clock.nanoTime
      took   = ended - started
      line   =
        s"${request.method.name} ${request.uri.path.renderString} $status in ${took / 1000000} ms"
      _ <- if RequestTelemetry.Probes(route) then log.debug(line) else log.info(line)
      _ <- Bridge.task(
             span.addAttribute(Attribute("http.response.status_code", status.toLong)) *>
               IO.whenA(status >= 500)(span.setStatus(StatusCode.Error)) *>
               span.end *>
               duration.record(
                 took.toDouble / TimeUnit.SECONDS.toNanos(1),
                 Attribute("http.request.method", request.method.name),
                 Attribute("http.route", route),
                 Attribute("http.response.status_code", status.toLong)
               )
           )
    } yield ()
  }
}

object RequestTelemetry {

  private val RequestIdHeader: CIString = CIString(Correlation.RequestIdHeader)

  /** What a test or a tool serving the routes without a [[Main]] measures with: nothing. */
  val noop: RequestTelemetry = new RequestTelemetry(Histogram.noop[IO, Double])

  def instance(meter: Meter[IO]): IO[RequestTelemetry] =
    meter
      .histogram[Double]("http.server.request.duration")
      .withUnit("s")
      .withDescription("Duration of HTTP server requests.")
      .create
      .map(new RequestTelemetry(_))

  private val Probes: Set[String] = Set("/healthz", "/readyz")

  /** Every path `horizon.api.Main` routes, as itself; GraphiQL's assets as one route. */
  private val Routes: Set[String] = Set(
    "/",
    "/api/graphql",
    "/login",
    "/callback",
    "/logout",
    "/auth/device/start",
    "/auth/device/poll",
    "/webhooks/ghe"
  ) ++ Probes

  private[http] def routeOf(path: String): String =
    if Routes(path) then path
    else if path == "/graphiql" || path.startsWith("/graphiql/") then "/graphiql"
    else "unmatched"
}
