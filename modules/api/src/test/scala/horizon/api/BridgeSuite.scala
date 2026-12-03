package horizon.api

import scala.concurrent.duration.*

import cats.effect.std.Dispatcher
import cats.effect.{Deferred, IO, Resource}
import weaver.IOSuite
import zio.ZIO

object BridgeSuite extends IOSuite {

  override type Res = Dispatcher[IO]

  override def sharedResource: Resource[IO, Dispatcher[IO]] = Dispatcher.parallel[IO]

  test("cancelling the IO interrupts the ZIO task it runs, so SIGTERM can stop the server") {
    dispatcher =>
      given Dispatcher[IO] = dispatcher
      for {
        started     <- Deferred[IO, Unit]
        interrupted <- Deferred[IO, Unit]
        task         = (Bridge.task(started.complete(()).void) *> ZIO.never)
                 .onInterrupt(Bridge.task(interrupted.complete(()).void).orDie)
        fiber   <- Bridge.toIO(task).start
        _       <- started.get.timeout(5.seconds)
        _       <- fiber.cancel.timeout(5.seconds)
        _       <- interrupted.get.timeout(5.seconds)
        outcome <- fiber.join
      } yield expect(outcome.isCanceled)
  }

  test("interrupting a ZIO fiber cancels the bridged IO and awaits its finalizer") { dispatcher =>
    given Dispatcher[IO] = dispatcher
    for {
      started   <- Deferred[IO, Unit]
      finalized <- Deferred[IO, Unit]
      task       = Bridge.task(started.complete(()) *> IO.never.onCancel(finalized.complete(()).void))
      _         <- Bridge.toIO(
             for {
               fiber <- task.fork
               _     <- Bridge.task(started.get.timeout(5.seconds))
               _     <- fiber.interrupt
             } yield ()
           )
      done <- finalized.tryGet
    } yield expect(done.isDefined)
  }

  test("a failed ZIO task fails the IO with the same error") {
    Bridge
      .toIO(ZIO.fail(RuntimeException("boom")))
      .attempt
      .map(result => expect(result.left.exists(_.getMessage == "boom")))
  }
}
