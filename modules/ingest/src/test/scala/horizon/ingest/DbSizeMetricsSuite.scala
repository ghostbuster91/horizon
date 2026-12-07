package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.{IO, Ref, Resource}
import io.opentelemetry.sdk.trace.data.SpanData
import org.typelevel.otel4s.oteljava.testkit.OtelJavaTestkit
import org.typelevel.otel4s.oteljava.testkit.metrics.data.{Metric, MetricData}
import skunk.Session
import weaver.SimpleIOSuite

import horizon.db.{Sessions, TestPostgres}
import horizon.telemetry.{Log, Telemetry}

object DbSizeMetricsSuite extends SimpleIOSuite {

  private def recordingLog(warnings: Ref[IO, List[String]]): Log[IO] =
    new Log[IO] {
      override def debug(message: => String): IO[Unit]                  = IO.unit
      override def info(message: => String): IO[Unit]                   = IO.unit
      override def warn(message: => String): IO[Unit]                   = warnings.update(_ :+ message)
      override def warn(message: => String, cause: Throwable): IO[Unit] =
        warnings.update(_ :+ message)
      override def error(message: => String): IO[Unit]                   = IO.unit
      override def error(message: => String, cause: Throwable): IO[Unit] = IO.unit
      override def withFields(fields: Map[String, String]): Log[IO]      = this
    }

  test(
    "reports database size and per-table sizes with partitions rolled up, without creating spans"
  ) {
    val database = TestPostgres.migrated("db_size_metrics")
    OtelJavaTestkit.inMemory[IO]().use { testkit =>
      for {
        tracer   <- testkit.tracerProvider.get("horizon")
        meter    <- testkit.meterProvider.get("horizon")
        warnings <- Ref.of[IO, List[String]](Nil)
        telemetry = Telemetry(tracer, meter)
        result   <- Sessions.pooled(database.config, tracer, meter).use { sessions =>
                    DbSizeMetrics.register(sessions, telemetry, recordingLog(warnings)).use { _ =>
                      for {
                        metrics <- testkit.collectMetrics[Metric]
                        spans   <- testkit.finishedSpans[SpanData]
                      } yield (metrics, spans)
                    }
                  }
        logged <- warnings.get
      } yield {
        val (metrics, spans) = result
        val byName           = metrics.map(m => m.name -> m).toMap

        val dbSizeExpectation = byName.get("horizon.db.size") match {
          case Some(m) =>
            m.data match {
              case MetricData.LongGauge(points) =>
                expect(m.unit == Some("By")) and
                  expect(points.size == 1) and
                  expect(points.head.value > 0L)
              case other => failure(s"Expected LongGauge for horizon.db.size, got $other")
            }
          case None => failure("Expected horizon.db.size to be recorded")
        }

        val tableSizeExpectation = byName.get("horizon.db.table.size") match {
          case Some(m) =>
            m.data match {
              case MetricData.LongGauge(points) =>
                val tables = points.flatMap { p =>
                  p.attributes.get[String]("db.collection.name").map(_.value -> p.value)
                }.toMap
                expect(m.unit == Some("By")) and
                  expect(tables.contains("repo")) and
                  expect(tables.contains("snapshot")) and
                  expect(tables.contains("symbol")) and
                  expect(tables.contains("definition")) and
                  expect(tables.contains("source_text_search")) and
                  expect(tables.contains("symbol_document")) and
                  expect(!tables.keys.exists(_.startsWith("symbol_document_p"))) and
                  expect(tables.values.forall(_ >= 0L))
              case other => failure(s"Expected LongGauge for horizon.db.table.size, got $other")
            }
          case None => failure("Expected horizon.db.table.size to be recorded")
        }

        dbSizeExpectation and
          tableSizeExpectation and
          expect(spans.isEmpty) and
          expect(logged.isEmpty)
      }
    }
  }

  test("logs a warning and skips recording when querying Postgres fails") {
    OtelJavaTestkit.inMemory[IO]().use { testkit =>
      for {
        tracer                            <- testkit.tracerProvider.get("horizon")
        meter                             <- testkit.meterProvider.get("horizon")
        warnings                          <- Ref.of[IO, List[String]](Nil)
        failing: Resource[IO, Session[IO]] =
          Resource.eval(IO.raiseError(RuntimeException("connection refused")))
        metrics <-
          DbSizeMetrics
            .register(failing, Telemetry(tracer, meter), recordingLog(warnings), timeout = 1.second)
            .use(_ => testkit.collectMetrics[Metric])
        logged <- warnings.get
      } yield {
        val dbMetrics = metrics.filter(_.name.startsWith("horizon.db."))
        expect(dbMetrics.isEmpty) and
          expect(logged.nonEmpty) and
          expect(logged.exists(_.contains("connection refused")))
      }
    }
  }

  test("does not borrow a session when telemetry is disabled") {
    for {
      borrows                           <- Ref.of[IO, Int](0)
      warnings                          <- Ref.of[IO, List[String]](Nil)
      counted: Resource[IO, Session[IO]] =
        Resource.eval(borrows.update(_ + 1) *> IO.raiseError(AssertionError("should not run")))
      _     <- DbSizeMetrics.register(counted, Telemetry.noop, recordingLog(warnings)).use(_ => IO.unit)
      count <- borrows.get
    } yield expect(count == 0)
  }
}
