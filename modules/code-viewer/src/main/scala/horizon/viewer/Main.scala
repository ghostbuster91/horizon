package horizon.viewer

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.scalajs.dom

/** The end of the world: the page's script reads which file it shows off its address, and
  * runs the viewer in its `<main>` once the api has said its queries' hashes. Without
  * either there is nothing it could show, so it says why instead.
  */
object Main {

  def main(args: Array[String]): Unit =
    IO(dom.document.querySelector("main"))
      .flatMap { root =>
        Address.parse(dom.window.location.pathname) match {
          case None =>
            IO(root.textContent =
              "This address names no file: /view/<owner>/<name>/<commit>/<path>"
            )
          case Some(address) =>
            Api.load.flatMap {
              case Right(api)    => Loop.run(api, address, View.mount(root))
              case Left(message) => IO(root.textContent = message)
            }
        }
      }
      .unsafeRunAndForget()
}
