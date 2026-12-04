package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.IO

import horizon.telemetry.{Log, LogContext}

/** Polls [[IngestWorker.runOnce]] forever — the process loop [[IngestJobs]]'s own doc
  * comment leaves to the caller ("a worker calls `claim` on whatever cadence it likes").
  *
  * A claimed job (`true`) means the queue might not be empty yet, so the next poll
  * happens immediately. An empty queue, or `runOnce` itself failing (the database or
  * object store being unreachable), backs off geometrically up to `maxInterval` so an
  * idle or wedged worker doesn't hammer Postgres with a tight loop of claims that can
  * only fail or find nothing — and resets to `minInterval` the moment there's work
  * again.
  */
final class IngestWorkerLoop private (logger: Log[IO]) {

  def run(
      worker: IngestWorker[IO],
      minInterval: FiniteDuration,
      maxInterval: FiniteDuration
  ): IO[Nothing] =
    step(worker, minInterval, minInterval, maxInterval)

  /** Runs a periodic background maintenance task (stale-job reaping, snapshot GC) on a
    * fixed cadence. Errors are logged and swallowed so a transient maintenance failure
    * never crashes the worker process.
    */
  def runMaintenance(interval: FiniteDuration)(task: IO[Unit]): IO[Nothing] =
    maintenanceStep(interval, task)

  private def maintenanceStep(interval: FiniteDuration, task: IO[Unit]): IO[Nothing] =
    task.attempt.flatMap {
      case Right(())   => IO.unit
      case Left(error) =>
        logger.error(s"ingest worker: maintenance failed: ${describe(error)}", error)
    } >> IO.sleep(interval) >> maintenanceStep(interval, task)

  private def step(
      worker: IngestWorker[IO],
      delay: FiniteDuration,
      minInterval: FiniteDuration,
      maxInterval: FiniteDuration
  ): IO[Nothing] =
    worker.runOnce.attempt.flatMap {
      case Right(true)  => step(worker, minInterval, minInterval, maxInterval)
      case Right(false) => backoff(worker, delay, minInterval, maxInterval)
      case Left(error)  =>
        logger.error(s"ingest worker: runOnce failed: ${describe(error)}", error) >>
          backoff(worker, delay, minInterval, maxInterval)
    }

  private def backoff(
      worker: IngestWorker[IO],
      delay: FiniteDuration,
      minInterval: FiniteDuration,
      maxInterval: FiniteDuration
  ): IO[Nothing] =
    IO.sleep(delay) >> step(worker, (delay * 2).min(maxInterval), minInterval, maxInterval)

  private def describe(error: Throwable): String =
    Option(error.getMessage).filter(_.nonEmpty).getOrElse(error.getClass.getName)
}

object IngestWorkerLoop {
  def instance(context: LogContext): IngestWorkerLoop =
    new IngestWorkerLoop(Log.instance[IO]("horizon.ingest.IngestWorkerLoop", context.current))
}
