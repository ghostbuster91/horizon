package horizon.viewer

import cats.effect.std.{Dispatcher, Queue, Supervisor}
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import org.scalajs.dom

/** Runs the viewer: one fiber takes each [[Action]] in turn, folds it into the [[State]]
  * with [[Viewer.update]], draws the result and starts the effects it asked for. Each
  * request runs on a fiber of its own and comes back as an action on the same queue, so
  * the state has one writer and is drawn in the order things happened.
  */
object Loop {

  def run(api: Api, address: Address, mount: (Action => Unit) => View): IO[Nothing] =
    (Dispatcher.parallel[IO], Supervisor[IO], Resource.eval(Queue.unbounded[IO, Action])).tupled
      .use { (dispatcher, supervisor, actions) =>
        val send: Action => Unit = action => dispatcher.unsafeRunAndForget(actions.offer(action))
        val (state, effects)     = Viewer.initial(address, Address.line(dom.window.location.hash))
        IO {
          dom.window.addEventListener(
            "hashchange",
            (_: dom.Event) => send(Action.LineChosen(Address.line(dom.window.location.hash)))
          )
          mount(send)
        }.flatMap { view =>
          def start(effect: Effect): IO[Unit] =
            supervisor.supervise(perform(api, effect).flatMap(_.traverse_(actions.offer))).void

          def loop(state: State): IO[Nothing] =
            actions.take.flatMap { action =>
              val (next, effects) = Viewer.update(state, action)
              IO(view.render(Some(state), next)) >> effects.traverse_(start) >> loop(next)
            }

          IO(view.render(None, state)) >> effects.traverse_(start) >> loop(state)
        }
      }

  /** A request comes back as the action it answers; a page effect comes back as none. */
  private def perform(api: Api, effect: Effect): IO[Option[Action]] =
    effect match {
      case Effect.LoadFile(address) =>
        api.file(address).map(result => Some(Action.FileLoaded(result)))

      case Effect.LoadSymbol(address, token, jump) =>
        api.symbolAt(address, token).map(result => Some(Action.SymbolLoaded(token, result, jump)))

      case Effect.LoadReferences(address, token, after) =>
        api
          .references(address, token, after)
          .map(result => Some(Action.ReferencesLoaded(token, result)))

      case Effect.Navigate(url) =>
        IO(dom.window.location.assign(url)).as(None)

      case Effect.Reveal(line) =>
        IO {
          Option(dom.document.getElementById(s"L${line + 1}")).foreach(
            _.asInstanceOf[scalajs.js.Dynamic].scrollIntoView(
              scalajs.js.Dynamic.literal(block = "center")
            )
          )
        }.as(None)
    }
}
