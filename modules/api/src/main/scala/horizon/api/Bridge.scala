package horizon.api

import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success}

import cats.effect.IO
import cats.effect.std.Dispatcher
import zio.{Runtime, Task, Unsafe, ZIO}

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
  */
object Bridge {

  /** Runs `io` through `dispatcher`, which [[AppResources]] acquires inside the running
    * `IO` — so it is always the runtime of the process actually running, never a
    * runtime handed in from outside it — and which cancels whatever is still in flight
    * when it is released, before the session pool goes.
    */
  def task[A](io: IO[A])(using dispatcher: Dispatcher[IO]): Task[A] =
    ZIO.asyncInterrupt { callback =>
      val (future, cancel) = dispatcher.unsafeToFutureCancelable(io)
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
