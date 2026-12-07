package horizon.admin

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.scalajs.dom

/** The end of the world: the page's script runs the panel in its `<main>`, with the
  * queries' hashes the page came with. Without them there is nothing it could ask, so it
  * says why instead.
  */
object Main {

  def main(args: Array[String]): Unit =
    IO(dom.document.querySelector("main"))
      .flatMap { root =>
        Api.fromPage.flatMap {
          case Right(api)    => Loop.run(api, View.mount(root))
          case Left(message) => IO(root.textContent = message)
        }
      }
      .unsafeRunAndForget()
}
