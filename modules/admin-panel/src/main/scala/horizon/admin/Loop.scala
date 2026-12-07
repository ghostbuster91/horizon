package horizon.admin

import cats.effect.std.{Dispatcher, Queue, Supervisor}
import cats.effect.syntax.all.*
import cats.effect.{IO, Resource}
import cats.syntax.all.*

/** Runs the panel: one fiber takes each [[Action]] in turn, folds it into the [[State]]
  * with [[Panel.update]], draws the result and starts the effects it asked for. Each
  * effect runs on a fiber of its own and comes back as an action on the same queue, so the
  * state has one writer and is drawn in the order things happened.
  */
object Loop {

  /** How many changes go to the API at once when many libraries are approved together. */
  private val Concurrency: Int = 4

  def run(api: Api, mount: (Action => Unit) => View): IO[Nothing] =
    (Dispatcher.parallel[IO], Supervisor[IO], Resource.eval(Queue.unbounded[IO, Action])).tupled
      .use { (dispatcher, supervisor, actions) =>
        val (state, effects) = Panel.initial
        IO(mount(action => dispatcher.unsafeRunAndForget(actions.offer(action))))
          .flatMap { view =>
            def start(effect: Effect): IO[Unit] =
              supervisor.supervise(perform(api, effect).flatMap(actions.offer)).void

            def loop(state: State): IO[Nothing] =
              actions.take.flatMap { action =>
                val (next, effects) = Panel.update(state, action)
                IO(view.render(next)) >> effects.traverse_(start) >> loop(next)
              }

            IO(view.render(state)) >> effects.traverse_(start) >> loop(state)
          }
      }

  private def perform(api: Api, effect: Effect): IO[Action] =
    effect match {
      case Effect.LoadViewer =>
        api.viewer.map(Action.SignedIn(_))

      case Effect.After(delay, action) =>
        IO.sleep(delay).as(action)

      case Effect.LoadLibraries(query, search) =>
        api.unindexed(query).map(Action.LibrariesLoaded(search, _))

      case Effect.LoadApprovals =>
        api.approvals.map(Action.ApprovalsLoaded(_))

      case Effect.ApproveEach(libraries) =>
        libraries
          .parTraverseN(Concurrency)(library => api.approve(library).tupleLeft(library))
          .map { results =>
            val failures = results.collect { case (library, Left(message)) =>
              s"${library.render}: $message"
            }
            val approved = results.size - failures.size
            val summary  =
              if failures.isEmpty then s"Approved ${plural(approved, "library", "libraries")}."
              else s"Approved $approved of ${plural(results.size, "library", "libraries")}:"
            Action.Changed(libraries, summary, failures)
          }

      case Effect.RevokeOne(library) =>
        api.revoke(library).map {
          case Right(true)  => Action.Changed(List(library), s"Revoked ${library.render}.", Nil)
          case Right(false) =>
            Action.Changed(List(library), s"${library.render} was not approved.", Nil)
          case Left(message) =>
            Action.Changed(List(library), s"Could not revoke ${library.render}:", List(message))
        }

      case Effect.RetryOne(library, version) =>
        val named = s"${library.render}:$version"
        api.retry(library, version).map {
          case Right(true)  => Action.Changed(List(library), s"Queued $named again.", Nil)
          case Right(false) =>
            Action.Changed(List(library), s"$named has no finished attempt to retry.", Nil)
          case Left(message) =>
            Action.Changed(List(library), s"Could not retry $named:", List(message))
        }
    }

  private[admin] def plural(count: Int, one: String, many: String): String =
    s"$count ${if count == 1 then one else many}"
}
