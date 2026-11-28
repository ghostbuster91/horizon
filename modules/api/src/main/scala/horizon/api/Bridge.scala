package horizon.api

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import zio.{Task, ZIO}

/** The one seam between this module's cats-effect `IO` (Skunk, JGit, the object store, the
  * `auth` module — everything else in this codebase) and Caliban's ZIO (`Task`, `ZQuery`).
  *
  * Rather than pushing ZIO through the database pool, git mirrors or object store, every
  * resolver calls into the existing `IO`-returning APIs and lifts the single result through
  * here. `unsafeToFuture` needs a runtime because it has to run the `IO` to completion on
  * *something*; the api role's `Main` supplies its own cats-effect `IORuntime` once at
  * startup; a `ZIO.fromFuture` is the cheapest honest bridge the other direction, since ZIO
  * has first-class support for adopting a `Future` it did not start.
  */
object Bridge {
  def task[A](io: IO[A])(using runtime: IORuntime): Task[A] =
    ZIO.fromFuture(_ => io.unsafeToFuture())
}
