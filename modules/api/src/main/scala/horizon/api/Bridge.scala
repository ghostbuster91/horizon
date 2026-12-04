package horizon.api

import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success}

import cats.effect.IO
import cats.effect.std.Dispatcher
import org.typelevel.otel4s.trace.Tracer
import zio.{Runtime, Task, Unsafe, ZIO}

import horizon.telemetry.{Log, LogContext}

/** The seam between this module's cats-effect `IO` (Skunk, JGit, the object store, the
  * `auth` module — everything else in this codebase) and Caliban's ZIO (`Task`, `ZQuery`).
  *
  * Rather than pushing ZIO through the database pool or object store, every
  * resolver calls into the existing `IO`-returning APIs and lifts the single result through
  * [[task]]. Both directions propagate cancellation so a client disconnect or SIGTERM
  * cancels in-flight Cats Effect fibers and releases leased Skunk sessions cleanly before
  * pool teardown.
  *
  * [[toIO]] is the one crossing the other way: `Main` running the whole server.
  *
  * A request's log fields and span cross with it (ADR 0032). The `Task` side keeps them as
  * ZIO log annotations, which every fiber the request forks inherits — Caliban's batched
  * `DataSource`s included — and [[task]] reads them and runs `io` under them, so a line a
  * resolver logs names its request and a statement Skunk runs is a child of its span.
  */
object Bridge {

  /** What [[task]] runs `IO` with: the `dispatcher` [[AppResources]] acquires inside the
    * running `IO` — so it is always the runtime of the process actually running, never a
    * runtime handed in from outside it — and which cancels whatever is still in flight
    * when it is released, before the session pool goes; and the `context` and `tracer`
    * a request's fields and span are put back into.
    */
  final case class Runner(dispatcher: Dispatcher[IO], context: LogContext, tracer: Tracer[IO]) {

    /** A logger for `IO` this runner runs: its lines carry the request's fields. */
    def log(name: String): Log[IO] = Log.instance[IO](name, context.current)
  }

  def task[A](io: IO[A])(using runner: Runner): Task[A] =
    ZIO.logAnnotations.flatMap(fields => run(underRequest(fields, io)))

  private def underRequest[A](fields: Map[String, String], io: IO[A])(using runner: Runner): IO[A] =
    if fields.isEmpty then io
    else
      runner.context.scoped(fields)(
        LogContext.spanOf(fields).fold(io)(span => runner.tracer.childScope(span)(io))
      )

  private def run[A](io: IO[A])(using runner: Runner): Task[A] =
    ZIO.asyncInterrupt { callback =>
      val (future, cancel) = runner.dispatcher.unsafeToFutureCancelable(io)
      future.onComplete {
        case Success(value) => callback(ZIO.succeed(value))
        case Failure(error) => callback(ZIO.fail(error))
      }(using ExecutionContext.parasitic)
      Left(ZIO.fromFuture(_ => cancel()).orDie)
    }

  /** Runs `task` on ZIO's default runtime, and **interrupts it when the `IO` is
    * cancelled**. That second half is the point: the server used to run inside
    * `IO.blocking { Runtime.default.unsafe.run(...) }`, which no cancellation can reach,
    * so SIGTERM — the IOApp cancelling its main fiber — waited on it forever, and the
    * process only ever died to SIGKILL.
    */
  def toIO[A](task: Task[A]): IO[A] =
    IO.fromFutureCancelable(IO {
      val running = Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))
      (running, IO.fromFuture(IO(running.cancel())).void)
    })
}
