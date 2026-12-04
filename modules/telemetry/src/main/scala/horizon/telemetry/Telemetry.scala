package horizon.telemetry

import scala.jdk.CollectionConverters.*

import cats.effect.std.Env
import cats.effect.{IO, Resource}
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.oteljava.OtelJava
import org.typelevel.otel4s.trace.Tracer

/** What a role traces and measures with (ADR 0032): otel4s's `Tracer` and `Meter`, the
  * same API Skunk 1.0 reports its statements through, so a request's or job's span is the
  * parent of the queries it runs.
  *
  * [[noop]] unless `HORIZON_OTEL_ENABLED=true`; then the OpenTelemetry Java SDK,
  * configured by the standard `OTEL_*` variables (`OTEL_EXPORTER_OTLP_ENDPOINT`,
  * `OTEL_TRACES_SAMPLER`, ...) and exporting OTLP over HTTP (`http/protobuf`) by default. Off by default because the
  * SDK's defaults export to `localhost:4317`, and a deployment with no collector there
  * would log an export failure every few seconds.
  *
  * Horizon's logs are not sent through OTel: they go to stderr as before, with `trace_id`
  * and `span_id` in each line's MDC, which is what joins a line to its trace.
  */
final case class Telemetry(tracer: Tracer[IO], meter: Meter[IO])

object Telemetry {

  val EnabledVariable: String = "HORIZON_OTEL_ENABLED"

  val noop: Telemetry = Telemetry(Tracer.noop[IO], Meter.noop[IO])

  /** The role's telemetry, named `serviceName` unless `OTEL_SERVICE_NAME` says otherwise.
    */
  def fromEnv(serviceName: String): Resource[IO, Telemetry] =
    Resource.eval(Env[IO].get(EnabledVariable)).flatMap {
      case Some(value) if value.trim.equalsIgnoreCase("true") => sdk(serviceName)
      case _                                                  => Resource.pure(noop)
    }

  /** Instrumentation scope: the library doing the measuring, which is Horizon itself. */
  private val Scope: String = "horizon"

  private[telemetry] def sdk(serviceName: String): Resource[IO, Telemetry] =
    OtelJava
      .autoConfigured[IO](
        // Defaults only: the SDK lets environment variables and system properties override
        // what a properties supplier gives.
        _.addPropertiesSupplier(() =>
          Map(
            "otel.service.name" -> serviceName,
            // The only protocol the JDK sender speaks (see build.sbt); the SDK's own default
            // is gRPC, which would fail the start for want of a gRPC sender.
            "otel.exporter.otlp.protocol" -> "http/protobuf",
            // Logs stay on stderr (see above); without this the SDK would also try to
            // export them, and find nothing bridged to export.
            "otel.logs.exporter" -> "none"
          ).asJava
        )
      )
      .evalMap(otel =>
        for {
          tracer <- otel.tracerProvider.get(Scope)
          meter  <- otel.meterProvider.get(Scope)
        } yield Telemetry(tracer, meter)
      )
}
