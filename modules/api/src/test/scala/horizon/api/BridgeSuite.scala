package horizon.api

import scala.concurrent.duration.*

import cats.effect.std.Dispatcher
import cats.effect.{Deferred, IO, Resource}
import org.typelevel.otel4s.trace.Tracer
import weaver.IOSuite
import zio.ZIO

import horizon.telemetry.LogContext

object BridgeSuite extends IOSuite {

  override type Res = Bridge.Runner

  override def sharedResource: Resource[IO, Bridge.Runner] =
    for {
      dispatcher <- Dispatcher.parallel[IO]
      context    <- Resource.eval(LogContext.instance(Tracer.noop[IO]))
    } yield Bridge.Runner(dispatcher, context, Tracer.noop[IO])

  test("cancelling the IO interrupts the ZIO task it runs, so SIGTERM can stop the server") {
    runner =>
      given Bridge.Runner = runner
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

  test("interrupting a ZIO fiber cancels the bridged IO and awaits its finalizer") { runner =>
    given Bridge.Runner = runner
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

  test("a request's log fields cross into the IO it runs, and only for that IO") { runner =>
    given Bridge.Runner = runner
    Bridge.toIO(
      for {
        inside  <- ZIO.logAnnotate("request_id", "r-1")(Bridge.task(runner.context.current))
        outside <- Bridge.task(runner.context.current)
      } yield expect(inside.get("request_id").contains("r-1")) and expect(outside.isEmpty)
    )
  }
}
