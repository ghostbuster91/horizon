package horizon.api.http

import cats.data.Kleisli
import cats.effect.std.Dispatcher
import cats.effect.{IO, Resource}
import org.http4s.{Header, HttpApp, Method, Request, Response, Status, Uri}
import org.typelevel.ci.CIString
import org.typelevel.otel4s.trace.Tracer
import weaver.IOSuite
import zio.Task
import zio.interop.catz.*

import horizon.api.Bridge
import horizon.telemetry.LogContext

object RequestTelemetrySuite extends IOSuite {

  override type Res = Bridge.Runner

  override def sharedResource: Resource[IO, Bridge.Runner] =
    for {
      dispatcher <- Dispatcher.parallel[IO]
      context    <- Resource.eval(LogContext.instance(Tracer.noop[IO]))
    } yield Bridge.Runner(dispatcher, context, Tracer.noop[IO])

  private val RequestId = CIString("X-Request-Id")

  /** Answers with the `request_id` a resolver's `IO` would log with. */
  private def echoing(using runner: Bridge.Runner): HttpApp[Task] =
    Kleisli(_ =>
      Bridge
        .task(runner.context.current)
        .map(fields => Response[Task](Status.Ok).withEntity(fields.getOrElse("request_id", "")))
    )

  private def answer(request: Request[Task])(using Bridge.Runner): IO[(String, String)] =
    Bridge.toIO(
      for {
        response <- RequestTelemetry.noop.wrap(echoing).run(request)
        body     <- response.as[String]
      } yield (response.headers.get(RequestId).fold("")(_.head.value), body)
    )

  test("a caller's plain request id names the request, in its IO and on its response") { runner =>
    given Bridge.Runner = runner
    answer(
      Request[Task](Method.GET, Uri.unsafeFromString("/healthz"))
        .putHeaders(Header.Raw(RequestId, "ci-42"))
    )
      .map { case (header, logged) => expect(header == "ci-42") and expect(logged == "ci-42") }
  }

  test("a request id Horizon would not log is replaced by one of its own") { runner =>
    given Bridge.Runner = runner
    answer(
      Request[Task](Method.GET, Uri.unsafeFromString("/healthz"))
        .putHeaders(Header.Raw(RequestId, "two words"))
    ).map { case (header, logged) =>
      expect(header != "two words") and expect(header.nonEmpty) and expect(logged == header)
    }
  }

  test("a request without one gets a fresh id per request") { runner =>
    given Bridge.Runner = runner
    val request         = Request[Task](Method.GET, Uri.unsafeFromString("/"))
    for {
      (first, _)  <- answer(request)
      (second, _) <- answer(request)
    } yield expect(first.nonEmpty) and expect(first != second)
  }

  pureTest("a path is measured by its route, and an unknown one as one route") {
    expect(RequestTelemetry.routeOf("/api/graphql") == "/api/graphql") and
      expect(RequestTelemetry.routeOf("/graphiql/assets/app.js") == "/graphiql") and
      expect(RequestTelemetry.routeOf("/wp-admin.php") == "unmatched")
  }
}
