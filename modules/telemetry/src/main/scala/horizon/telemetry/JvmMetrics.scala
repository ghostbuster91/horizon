package horizon.telemetry

import java.lang.management.{BufferPoolMXBean, ManagementFactory, MemoryType}
import java.util.Locale
import javax.management.openmbean.CompositeData
import javax.management.{
  Notification,
  NotificationEmitter,
  NotificationFilter,
  NotificationListener
}

import scala.jdk.CollectionConverters.*

import cats.effect.std.Dispatcher
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import com.sun.management.{GarbageCollectionNotificationInfo, OperatingSystemMXBean}
import org.typelevel.otel4s.metrics.{BucketBoundaries, Histogram, Meter, ObservableMeasurement}
import org.typelevel.otel4s.{Attribute, Attributes}

/** JVM runtime metrics under OpenTelemetry's semantic-convention names (ADR 0040), built
  * directly on `java.lang.management` and otel4s so Horizon carries no `-alpha` OTel
  * instrumentation artifacts.
  *
  * Registered by [[Telemetry.sdk]] when `HORIZON_OTEL_ENABLED=true`; does nothing on a
  * disabled/no-op meter, attaching neither MXBean callbacks nor GC notification listeners.
  */
object JvmMetrics {

  /** OTel JVM semantic convention explicit bucket boundaries for `jvm.gc.duration` (s). */
  val GcDurationBuckets: BucketBoundaries = BucketBoundaries(0.01, 0.1, 1.0, 10.0)

  private val MemoryTypeAttr: String    = "jvm.memory.type"
  private val MemoryPoolAttr: String    = "jvm.memory.pool.name"
  private val BufferPoolAttr: String    = "jvm.buffer.pool.name"
  private val ThreadDaemonAttr: String  = "jvm.thread.daemon"
  private val ThreadStateAttr: String   = "jvm.thread.state"
  private val GcNameAttr: String        = "jvm.gc.name"
  private val GcActionAttr: String      = "jvm.gc.action"
  private val MemoryTypeHeap: String    = "heap"
  private val MemoryTypeNonHeap: String = "non_heap"

  private val gcNotificationFilter: NotificationFilter =
    (notification: Notification) =>
      notification.getType == GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION

  def register(meter: Meter[IO]): Resource[IO, Unit] =
    Resource
      .eval(meter.meta.isEnabled)
      .ifM(
        registerObservables(meter) *> registerGcDuration(meter),
        Resource.unit
      )

  private def registerObservables(meter: Meter[IO]): Resource[IO, Unit] =
    meter.batchCallback.of(
      meter
        .observableUpDownCounter[Long]("jvm.memory.used")
        .withUnit("By")
        .withDescription("Measure of memory used.")
        .createObserver,
      meter
        .observableUpDownCounter[Long]("jvm.memory.committed")
        .withUnit("By")
        .withDescription("Measure of memory committed.")
        .createObserver,
      meter
        .observableUpDownCounter[Long]("jvm.memory.limit")
        .withUnit("By")
        .withDescription("Measure of max obtainable memory.")
        .createObserver,
      meter
        .observableUpDownCounter[Long]("jvm.memory.used_after_last_gc")
        .withUnit("By")
        .withDescription(
          "Measure of memory used, as measured after the most recent garbage collection event on this pool."
        )
        .createObserver,
      meter
        .observableUpDownCounter[Long]("jvm.buffer.memory.used")
        .withUnit("By")
        .withDescription("Measure of memory used by buffers.")
        .createObserver,
      meter
        .observableUpDownCounter[Long]("jvm.thread.count")
        .withUnit("{thread}")
        .withDescription("Number of executing platform threads.")
        .createObserver,
      meter
        .observableUpDownCounter[Long]("jvm.class.count")
        .withUnit("{class}")
        .withDescription("Number of classes currently loaded.")
        .createObserver,
      meter
        .observableGauge[Double]("jvm.cpu.recent_utilization")
        .withUnit("1")
        .withDescription("Recent CPU utilization for the process as reported by the JVM.")
        .createObserver
    ) {
      (
          memoryUsed,
          memoryCommitted,
          memoryLimit,
          memoryUsedAfterLastGc,
          bufferMemoryUsed,
          threadCount,
          classCount,
          cpuUtilization
      ) =>
        collectMemoryPools(memoryUsed, memoryCommitted, memoryLimit, memoryUsedAfterLastGc) *>
          collectBufferPools(bufferMemoryUsed) *>
          collectThreads(threadCount) *>
          collectClasses(classCount) *>
          collectCpu(cpuUtilization)
    }

  private def collectMemoryPools(
      used: ObservableMeasurement[IO, Long],
      committed: ObservableMeasurement[IO, Long],
      limit: ObservableMeasurement[IO, Long],
      usedAfterLastGc: ObservableMeasurement[IO, Long]
  ): IO[Unit] =
    IO(ManagementFactory.getMemoryPoolMXBeans.asScala.toList).flatMap { pools =>
      pools.traverse_ { pool =>
        IO {
          val memType = pool.getType match {
            case MemoryType.HEAP     => MemoryTypeHeap
            case MemoryType.NON_HEAP => MemoryTypeNonHeap
          }
          val attrs = Attributes(
            Attribute(MemoryTypeAttr, memType),
            Attribute(MemoryPoolAttr, pool.getName)
          )
          val usage           = Option(pool.getUsage)
          val collectionUsage = Option(pool.getCollectionUsage)
          (attrs, usage, collectionUsage)
        }.flatMap { case (attrs, usageOpt, collectionUsageOpt) =>
          val recordUsage = usageOpt.traverse_ { usage =>
            used.record(usage.getUsed, attrs) *>
              committed.record(usage.getCommitted, attrs) *>
              IO.whenA(usage.getMax >= 0L)(limit.record(usage.getMax, attrs))
          }
          val recordAfterGc = collectionUsageOpt.traverse_ { usage =>
            IO.whenA(usage.getUsed >= 0L)(usedAfterLastGc.record(usage.getUsed, attrs))
          }
          recordUsage *> recordAfterGc
        }
      }
    }

  private def collectBufferPools(bufferMemoryUsed: ObservableMeasurement[IO, Long]): IO[Unit] =
    IO {
      ManagementFactory
        .getPlatformMXBeans(classOf[BufferPoolMXBean])
        .asScala
        .toList
        .map(pool => (pool.getName, pool.getMemoryUsed))
    }.flatMap { pools =>
      pools.traverse_ { case (name, bytes) =>
        IO.whenA(bytes >= 0L)(
          bufferMemoryUsed.record(bytes, Attribute(BufferPoolAttr, name))
        )
      }
    }

  private def collectThreads(threadCount: ObservableMeasurement[IO, Long]): IO[Unit] =
    IO {
      val bean  = ManagementFactory.getThreadMXBean
      val infos = bean.getThreadInfo(bean.getAllThreadIds, 0)
      infos.iterator
        .filter(_ != null)
        .toVector
        .groupMapReduce(info => (info.isDaemon, info.getThreadState.name.toLowerCase(Locale.ROOT)))(
          _ => 1L
        )(_ + _)
        .toList
    }.flatMap { counts =>
      counts.traverse_ { case ((daemon, state), count) =>
        threadCount.record(
          count,
          Attribute(ThreadDaemonAttr, daemon),
          Attribute(ThreadStateAttr, state)
        )
      }
    }

  private def collectClasses(classCount: ObservableMeasurement[IO, Long]): IO[Unit] =
    IO(ManagementFactory.getClassLoadingMXBean.getLoadedClassCount.toLong)
      .flatMap(classCount.record(_))

  private def collectCpu(cpuUtilization: ObservableMeasurement[IO, Double]): IO[Unit] =
    IO {
      ManagementFactory.getOperatingSystemMXBean match {
        case os: OperatingSystemMXBean => os.getProcessCpuLoad
        case _                         => -1.0
      }
    }.flatMap { load =>
      IO.whenA(load >= 0.0 && !load.isNaN)(cpuUtilization.record(load))
    }

  private def registerGcDuration(meter: Meter[IO]): Resource[IO, Unit] =
    for {
      histogram <- Resource.eval(
                     meter
                       .histogram[Double]("jvm.gc.duration")
                       .withUnit("s")
                       .withDescription("Duration of JVM garbage collection actions.")
                       .withExplicitBucketBoundaries(GcDurationBuckets)
                       .create
                   )
      dispatcher <- Dispatcher.parallel[IO]
      emitters   <- Resource.eval(
                    IO(
                      ManagementFactory.getGarbageCollectorMXBeans.asScala.toList.collect {
                        case emitter: NotificationEmitter => emitter
                      }
                    )
                  )
      listener = gcNotificationListener(histogram, dispatcher)
      _       <- emitters.traverse_ { emitter =>
             Resource.make(
               IO(emitter.addNotificationListener(listener, gcNotificationFilter, null))
             )(_ => IO(emitter.removeNotificationListener(listener)).void.handleError(_ => ()))
           }
    } yield ()

  private[telemetry] def gcNotificationListener(
      histogram: Histogram[IO, Double],
      dispatcher: Dispatcher[IO]
  ): NotificationListener =
    (notification: Notification, _: AnyRef) =>
      notification.getUserData match {
        case data: CompositeData =>
          val info = GarbageCollectionNotificationInfo.from(data)
          Option(info.getGcInfo).foreach { gcInfo =>
            val durationSeconds = gcInfo.getDuration.toDouble / 1000.0
            val record          = histogram.record(
              durationSeconds,
              Attribute(GcNameAttr, info.getGcName),
              Attribute(GcActionAttr, info.getGcAction)
            )
            // Fires on the JVM's GC notification thread: never block it.
            try dispatcher.unsafeRunAndForget(record)
            catch {
              case _: IllegalStateException => ()
            }
          }
        case _ => ()
      }
}
