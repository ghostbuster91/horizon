package horizon.telemetry

import scala.concurrent.duration.*

import cats.effect.IO
import org.typelevel.otel4s.instrumentation.ce.IORuntimeMetrics
import org.typelevel.otel4s.metrics.{Meter, MeterProvider}
import org.typelevel.otel4s.oteljava.testkit.metrics.MetricsTestkit
import org.typelevel.otel4s.oteljava.testkit.metrics.data.{Metric, MetricData}
import weaver.SimpleIOSuite

object JvmMetricsSuite extends SimpleIOSuite {

  private val validThreadStates: Set[String] =
    Thread.State.values.map(_.name.toLowerCase(java.util.Locale.ROOT)).toSet

  test("records JVM memory, buffer, thread, class and CPU metrics under OTel semantic names") {
    MetricsTestkit.inMemory[IO]().use { testkit =>
      for {
        meter   <- testkit.meterProvider.get("horizon")
        metrics <- JvmMetrics.register(meter).use { _ =>
                     // Trigger one GC so `jvm.memory.used_after_last_gc` and `jvm.cpu.recent_utilization`
                     // have observations available on a freshly forked test JVM.
                     IO(System.gc()) *> testkit.collectMetrics[Metric]
                   }
      } yield {
        val byName = metrics.map(m => m.name -> m).toMap

        val memoryUsed      = byName.get("jvm.memory.used")
        val memoryCommitted = byName.get("jvm.memory.committed")
        val memoryLimit     = byName.get("jvm.memory.limit")
        val memoryAfterGc   = byName.get("jvm.memory.used_after_last_gc")
        val bufferUsed      = byName.get("jvm.buffer.memory.used")
        val threadCount     = byName.get("jvm.thread.count")
        val classCount      = byName.get("jvm.class.count")
        val cpuUtil         = byName.get("jvm.cpu.recent_utilization")

        def checkMemoryMetric(metricOpt: Option[Metric], requirePositive: Boolean) =
          metricOpt match {
            case Some(m) =>
              m.data match {
                case MetricData.LongSum(points) =>
                  expect(m.unit == Some("By")) and
                    expect(points.nonEmpty) and
                    expect(points.forall(_.value >= 0L)) and
                    expect(!requirePositive || points.exists(_.value > 0L)) and
                    expect(points.forall { p =>
                      val memType = p.attributes.get[String]("jvm.memory.type").map(_.value)
                      val pool    = p.attributes.get[String]("jvm.memory.pool.name").map(_.value)
                      memType.exists(t => t == "heap" || t == "non_heap") &&
                      pool.exists(_.nonEmpty)
                    })
                case other => failure(s"Expected LongSum for ${m.name}, got $other")
              }
            case None => failure("Expected memory metric to be recorded")
          }

        val bufferExpectation = bufferUsed match {
          case Some(m) =>
            m.data match {
              case MetricData.LongSum(points) =>
                expect(m.unit == Some("By")) and
                  expect(points.nonEmpty) and
                  expect(points.forall(_.value >= 0L)) and
                  expect(
                    points.exists(
                      _.attributes.get[String]("jvm.buffer.pool.name").map(_.value) == Some(
                        "direct"
                      )
                    )
                  )
              case other => failure(s"Expected LongSum for jvm.buffer.memory.used, got $other")
            }
          case None => failure("Expected jvm.buffer.memory.used to be recorded")
        }

        val threadExpectation = threadCount match {
          case Some(m) =>
            m.data match {
              case MetricData.LongSum(points) =>
                expect(m.unit == Some("{thread}")) and
                  expect(points.nonEmpty) and
                  expect(points.forall(_.value > 0L)) and
                  expect(points.forall { p =>
                    val daemon = p.attributes.get[Boolean]("jvm.thread.daemon")
                    val state  = p.attributes.get[String]("jvm.thread.state").map(_.value)
                    daemon.isDefined && state.exists(validThreadStates.contains)
                  })
              case other => failure(s"Expected LongSum for jvm.thread.count, got $other")
            }
          case None => failure("Expected jvm.thread.count to be recorded")
        }

        val classExpectation = classCount match {
          case Some(m) =>
            m.data match {
              case MetricData.LongSum(points) =>
                expect(m.unit == Some("{class}")) and
                  expect(points.size == 1) and
                  expect(points.head.value > 0L)
              case other => failure(s"Expected LongSum for jvm.class.count, got $other")
            }
          case None => failure("Expected jvm.class.count to be recorded")
        }

        // `getProcessCpuLoad` may return -1.0 before the JVM has a sample; if recorded,
        // it must be a DoubleGauge in [0.0, 1.0] with unit "1".
        val cpuExpectation = cpuUtil match {
          case Some(m) =>
            m.data match {
              case MetricData.DoubleGauge(points) =>
                expect(m.unit == Some("1")) and
                  expect(points.nonEmpty) and
                  expect(points.forall(p => p.value >= 0.0 && p.value <= 1.0))
              case other =>
                failure(s"Expected DoubleGauge for jvm.cpu.recent_utilization, got $other")
            }
          case None => success
        }

        checkMemoryMetric(memoryUsed, requirePositive = true) and
          checkMemoryMetric(memoryCommitted, requirePositive = true) and
          checkMemoryMetric(memoryLimit, requirePositive = true) and
          checkMemoryMetric(memoryAfterGc, requirePositive = false) and
          bufferExpectation and
          threadExpectation and
          classExpectation and
          cpuExpectation
      }
    }
  }

  test("records jvm.gc.duration histogram with OTel bucket boundaries on GC notifications") {
    MetricsTestkit.inMemory[IO]().use { testkit =>
      for {
        meter <- testkit.meterProvider.get("horizon")
        gc    <- JvmMetrics.register(meter).use { _ =>
                def poll(attemptsLeft: Int): IO[Option[Metric]] =
                  testkit.collectMetrics[Metric].flatMap { metrics =>
                    metrics.find(_.name == "jvm.gc.duration") match {
                      case some @ Some(_)           => IO.pure(some)
                      case None if attemptsLeft > 0 =>
                        IO.sleep(25.millis) *> poll(attemptsLeft - 1)
                      case None => IO.pure(None)
                    }
                  }
                IO(System.gc()) *> poll(80)
              }
      } yield gc match {
        case Some(m) =>
          m.data match {
            case MetricData.Histogram(points) =>
              expect(m.unit == Some("s")) and
                expect(points.nonEmpty) and
                expect(points.forall { p =>
                  p.value.count > 0L &&
                  p.value.sum >= 0.0 &&
                  p.value.boundaries == List(0.01, 0.1, 1.0, 10.0) &&
                  p.attributes.get[String]("jvm.gc.name").exists(_.value.nonEmpty) &&
                  p.attributes.get[String]("jvm.gc.action").exists(_.value.nonEmpty)
                })
            case other => failure(s"Expected Histogram for jvm.gc.duration, got $other")
          }
        case None => failure("Expected jvm.gc.duration to be recorded after System.gc()")
      }
    }
  }

  test("registers Cats Effect IORuntimeMetrics against the active IORuntime") {
    MetricsTestkit.inMemory[IO]().use { testkit =>
      given MeterProvider[IO] = testkit.meterProvider
      IORuntimeMetrics
        .register[IO](cats.effect.unsafe.IORuntime.global.metrics, IORuntimeMetrics.Config.default)
        .use(_ => testkit.collectMetrics[Metric])
        .map { metrics =>
          val names = metrics.map(_.name).toSet
          expect(names.contains("cats.effect.runtime.cpu.starvation.count")) and
            expect(names.exists(_.startsWith("cats.effect.runtime.wstp.")))
        }
    }
  }

  test("registering on Meter.noop is a no-op") {
    JvmMetrics.register(Meter.noop[IO]).use(_ => IO.pure(success))
  }
}
