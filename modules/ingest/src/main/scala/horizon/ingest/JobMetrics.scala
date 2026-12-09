package horizon.ingest

import scala.concurrent.duration.FiniteDuration

import cats.effect.IO
import cats.syntax.apply.*
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.{Counter, Histogram, Meter}

/** How one claimed ingest job landed: what the worker logs and measures it by. */
enum JobOutcome(val wireName: String) {

  /** Ingested, or kept (ADR 0026): then nothing was written. */
  case Ready(summary: IngestSummary) extends JobOutcome("ready")

  /** Failed; `requeued` says whether another attempt is coming. */
  case Failed(error: String, permanent: Boolean, requeued: Boolean) extends JobOutcome("failed")

  /** Handed back to the queue by a worker shutting down, no attempt spent. */
  case Released extends JobOutcome("released")

  /** Put back to wait for the release of its commit, which another job is ingesting
    * (ADR 0050); no attempt spent.
    */
  case Deferred extends JobOutcome("deferred")

  /** Another worker owns the job now; this one stopped. */
  case ClaimLost extends JobOutcome("claim_lost")
}

/** The worker's instruments (ADR 0032): how long jobs take, by how they landed, and how
  * many documents they ingest. Made once per process, since an instrument is looked up by
  * name each time it is created.
  */
trait JobMetrics {
  def record(outcome: JobOutcome, took: FiniteDuration): IO[Unit]
}

object JobMetrics {

  val noop: JobMetrics = (_, _) => IO.unit

  def instance(meter: Meter[IO]): IO[JobMetrics] =
    (
      meter
        .histogram[Double]("horizon.ingest.job.duration")
        .withUnit("s")
        .withDescription("Time from claiming an ingest job to landing it.")
        .create,
      meter
        .counter[Long]("horizon.ingest.documents")
        .withUnit("{document}")
        .withDescription("Documents ingested into snapshots.")
        .create
    ).mapN(Instance(_, _))

  private final class Instance private[JobMetrics] (
      duration: Histogram[IO, Double],
      documents: Counter[IO, Long]
  ) extends JobMetrics {

    override def record(outcome: JobOutcome, took: FiniteDuration): IO[Unit] = {
      val landed = Attribute("horizon.ingest.outcome", outcome.wireName)
      val kept   = outcome match {
        case JobOutcome.Ready(summary) => List(Attribute("horizon.ingest.kept", summary.kept))
        case _                         => Nil
      }
      duration.record(took.toNanos.toDouble / 1e9, landed :: kept) *>
        (outcome match {
          case JobOutcome.Ready(summary) if summary.documents > 0 =>
            documents.add(summary.documents.toLong)
          case _ => IO.unit
        })
    }
  }

  private object Instance {
    def apply(duration: Histogram[IO, Double], documents: Counter[IO, Long]): Instance =
      new Instance(duration, documents)
  }
}
