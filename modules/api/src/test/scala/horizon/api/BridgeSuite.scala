package horizon.api

import scala.concurrent.duration.*

import cats.effect.unsafe.IORuntime
import cats.effect.{Deferred, IO}
import weaver.SimpleIOSuite
import zio.ZIO

object BridgeSuite extends SimpleIOSuite {

  private given IORuntime = IORuntime.global

  test("cancelling the IO interrupts the ZIO task it runs, so SIGTERM can stop the server") {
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

  test("a failed ZIO task fails the IO with the same error") {
    Bridge
      .toIO(ZIO.fail(RuntimeException("boom")))
      .attempt
      .map(result => expect(result.left.exists(_.getMessage == "boom")))
  }
}
