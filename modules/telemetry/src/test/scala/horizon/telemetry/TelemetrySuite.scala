package horizon.telemetry

import cats.effect.unsafe.IORuntime
import weaver.SimpleIOSuite

object TelemetrySuite extends SimpleIOSuite {

  // What `HORIZON_OTEL_ENABLED=true` builds. The SDK finds its exporters and their senders
  // on the classpath at start, so a sender missing from the build fails here rather than
  // at a deployment's first start: the JDK sender speaks only HTTP, and the SDK's own
  // default protocol, gRPC, failed exactly that way.
  test("the OpenTelemetry SDK starts and stops with Horizon's defaults") {
    Telemetry
      .sdk("horizon-test", Some(IORuntime.global.metrics))
      .use(telemetry =>
        telemetry.tracer.span("probe").surround(telemetry.tracer.currentSpanContext)
      )
      .map(span => expect(span.exists(_.isValid)))
  }
}
