package horizon.telemetry

import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.{Logger, LoggerContext}
import ch.qos.logback.core.read.ListAppender
import org.slf4j.{LoggerFactory, MDC}
import org.typelevel.otel4s.trace.Tracer
import weaver.IOSuite

object LogSuite extends IOSuite {

  override type Res = LogContext

  override def sharedResource: Resource[IO, LogContext] =
    Resource.eval(LogContext.instance(Tracer.noop[IO]))

  /** The lines `name` writes while `io` runs, through a list appender attached for it. */
  private def captured[A](name: String)(io: IO[A]): IO[(A, List[ILoggingEvent])] =
    Resource
      .make(IO {
        val logger   = LoggerFactory.getLogger(name).asInstanceOf[Logger]
        val appender = ListAppender[ILoggingEvent]()
        appender.setContext(LoggerFactory.getILoggerFactory.asInstanceOf[LoggerContext])
        appender.start()
        logger.addAppender(appender)
        (logger, appender)
      }) { case (logger, appender) => IO(logger.detachAppender(appender)).void }
      .use { case (_, appender) => io.map(a => (a, appender.list.asScala.toList)) }

  private def mdc(event: ILoggingEvent): Map[String, String] =
    event.getMDCPropertyMap.asScala.toMap

  test("a line carries its context's fields and its logger's own, as MDC") { context =>
    val log = Log.instance[IO]("test.fields", context.current).withFields(Map("worker" -> "w1"))
    captured("test.fields")(context.scoped(Map("job_id" -> "7"))(log.info("hello"))).map {
      case (_, events) =>
        expect(events.map(_.getFormattedMessage) == List("hello")) and
          expect(events.map(mdc) == List(Map("job_id" -> "7", "worker" -> "w1")))
    }
  }

  test("the MDC is left as it was found once the line is written") { context =>
    val log = Log.instance[IO]("test.restore", context.current)
    for {
      before <- IO(Option(MDC.getCopyOfContextMap).map(_.asScala.toMap).getOrElse(Map.empty))
      after  <- context.scoped(Map("request_id" -> "r"))(
                 log.info("x") *> IO(Option(MDC.getCopyOfContextMap).map(_.asScala.toMap))
               )
    } yield expect(after.getOrElse(Map.empty) == before)
  }

  test("a scope's fields end with it, and a fiber started inside it inherits them") { context =>
    for {
      inherited <-
        context.scoped(Map("job_id" -> "1"))(context.current.start.flatMap(_.joinWithNever))
      after <- context.current
    } yield expect(inherited == Map("job_id" -> "1")) and expect(after.isEmpty)
  }

  test("nested scopes add to the outer one's fields and restore them") { context =>
    context
      .scoped(Map("a" -> "1"))(
        (context.scoped(Map("b" -> "2"))(context.current), context.current).tupled
      )
      .map { case (inner, outer) =>
        expect(inner == Map("a" -> "1", "b" -> "2")) and expect(outer == Map("a" -> "1"))
      }
  }

  test("a line below its logger's level is not written") { context =>
    val name = "test.level"
    IO(
      LoggerFactory.getLogger(name).asInstanceOf[Logger].setLevel(ch.qos.logback.classic.Level.INFO)
    ) *>
      captured(name)(Log.instance[IO](name, context.current).debug("hidden")).map {
        case (_, events) => expect(events.isEmpty)
      }
  }

  pureTest("a request id is kept only when it is short and plain") {
    expect(Correlation.accepted(Some("abc-123_x.y:z")).contains("abc-123_x.y:z")) and
      expect(Correlation.accepted(Some("has space")).isEmpty) and
      expect(Correlation.accepted(Some("line\nbreak")).isEmpty) and
      expect(Correlation.accepted(Some("x" * 129)).isEmpty) and
      expect(Correlation.accepted(Some("")).isEmpty) and
      expect(Correlation.accepted(None).isEmpty)
  }

  pureTest("a span's fields describe it so that it can be put back together") {
    val fields = Map(
      Correlation.Fields.TraceId    -> "4bf92f3577b34da6a3ce929d0e0e4736",
      Correlation.Fields.SpanId     -> "00f067aa0ba902b7",
      Correlation.Fields.TraceFlags -> "01"
    )
    val span = LogContext.spanOf(fields)
    expect(span.map(LogContext.spanFields).contains(fields)) and
      expect(LogContext.spanOf(fields.updated(Correlation.Fields.TraceId, "0" * 32)).isEmpty) and
      expect(LogContext.spanOf(Map.empty).isEmpty)
  }
}
