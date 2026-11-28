package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.IO
import cats.effect.std.Console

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
object IngestWorkerLoop {

  def run(
      worker: IngestWorker[IO],
      minInterval: FiniteDuration,
      maxInterval: FiniteDuration
  ): IO[Nothing] =
    step(worker, minInterval, minInterval, maxInterval)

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
        Console[IO].errorln(s"ingest worker: runOnce failed: ${error.getMessage}") >>
          backoff(worker, delay, minInterval, maxInterval)
    }

  private def backoff(
      worker: IngestWorker[IO],
      delay: FiniteDuration,
      minInterval: FiniteDuration,
      maxInterval: FiniteDuration
  ): IO[Nothing] =
    IO.sleep(delay) >> step(worker, (delay * 2).min(maxInterval), minInterval, maxInterval)
}
