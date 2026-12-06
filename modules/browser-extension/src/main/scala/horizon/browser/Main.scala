package horizon.browser

import scala.scalajs.js.annotation.JSExportTopLevel

import cats.effect.unsafe.implicits.global

/** The three ways the one linked script is entered (ADR 0035). The extension's files load
  * `horizon.js` and then call one of these: `background-worker.js` / `background-start.js`,
  * `content-start.js`, `options-start.js`. This is the end of the world, the only place a
  * program is run.
  */
object Main {

  @JSExportTopLevel("horizonBackground")
  def background(): Unit = Background.start.unsafeRunSync()

  @JSExportTopLevel("horizonContent")
  def content(): Unit = Content.run.unsafeRunAndForget()

  @JSExportTopLevel("horizonOptions")
  def options(): Unit = Options.run.unsafeRunAndForget()
}
