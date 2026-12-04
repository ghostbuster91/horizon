package horizon.telemetry

import cats.effect.{IO, IOLocal}
import cats.syntax.apply.*
import org.typelevel.otel4s.trace.{SpanContext, TraceFlags, TraceState, Tracer}
import scodec.bits.ByteVector

import horizon.telemetry.Correlation.Fields

/** The fields every log line of the current fiber carries: a request's `request_id`, a
  * job's `job_id`, ..., and the current span's `trace_id` and `span_id` (ADR 0032).
  * Fiber-scoped, not thread-scoped: SLF4J's MDC is a thread local, and a fiber hops
  * threads at every async boundary, so a field put in the MDC once would end up on some
  * other fiber's lines. [[Log]] copies these fields into the MDC for the one synchronous
  * call that writes a line, and takes them out again.
  *
  * A fiber started inside [[scoped]] starts with a copy of its parent's fields, so a
  * `parTraverse` under a job's scope logs with the job's fields too.
  */
trait LogContext {

  /** The current fiber's fields, the current span's included. */
  def current: IO[Map[String, String]]

  /** Runs `io` with `fields` added to the current ones, and restores them after. */
  def scoped[A](fields: Map[String, String])(io: IO[A]): IO[A]
}

object LogContext {

  /** `instance`, not `apply`: one per process, made at startup and shared by everything
    * that logs in it. `tracer` is where the current span comes from.
    */
  def instance(tracer: Tracer[IO]): IO[LogContext] =
    IOLocal(Map.empty[String, String]).map(Local(_, tracer))

  /** A context that carries nothing: for a component built without one, such as in a
    * test that does not look at its log lines.
    */
  val detached: LogContext = new LogContext {
    override def current: IO[Map[String, String]] = IO.pure(Map.empty)

    override def scoped[A](fields: Map[String, String])(io: IO[A]): IO[A] = io
  }

  /** A span's fields, as they are logged and as the API carries a span across into `IO`.
    * None for no span or a no-op one, whose ids are all zeros.
    */
  def spanFields(span: SpanContext): Map[String, String] =
    if span.isValid then
      Map(
        Fields.TraceId    -> span.traceIdHex,
        Fields.SpanId     -> span.spanIdHex,
        Fields.TraceFlags -> span.traceFlags.toHex
      )
    else Map.empty

  /** The span [[spanFields]] describes, back again: how the API's `Task` side, which keeps
    * the request's span only as its log annotations, hands it to the `IO` it runs.
    */
  def spanOf(fields: Map[String, String]): Option[SpanContext] =
    (
      fields.get(Fields.TraceId).flatMap(ByteVector.fromHex(_)),
      fields.get(Fields.SpanId).flatMap(ByteVector.fromHex(_)),
      fields.get(Fields.TraceFlags).flatMap(TraceFlags.fromHex)
    ).mapN(SpanContext(_, _, _, TraceState.empty, remote = false)).filter(_.isValid)

  private final class Local private[LogContext] (
      local: IOLocal[Map[String, String]],
      tracer: Tracer[IO]
  ) extends LogContext {

    override def current: IO[Map[String, String]] =
      (local.get, tracer.currentSpanContext).mapN((fields, span) =>
        fields ++ span.fold(Map.empty)(spanFields)
      )

    override def scoped[A](fields: Map[String, String])(io: IO[A]): IO[A] =
      local.get.flatMap(outer => (local.set(outer ++ fields) *> io).guarantee(local.set(outer)))
  }

  private object Local {
    def apply(local: IOLocal[Map[String, String]], tracer: Tracer[IO]): Local =
      new Local(local, tracer)
  }
}
