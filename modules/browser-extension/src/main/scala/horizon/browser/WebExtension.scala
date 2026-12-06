package horizon.browser

import scala.scalajs.js
import scala.scalajs.js.annotation.{JSGlobal, JSName}
import scala.scalajs.js.typedarray.Uint8Array

import org.scalajs.dom

/** The slice of the WebExtension API the extension uses, as Firefox's `browser` and
  * Chrome's `chrome` both offer it in Manifest V3: every call answers with a promise.
  * Declared by hand, and only what is called, rather than through a facade library.
  */
@js.native
trait WebExtension extends js.Object {
  val runtime: Runtime            = js.native
  val storage: Storage            = js.native
  val permissions: PermissionsApi = js.native
  val scripting: Scripting        = js.native
  val tabs: Tabs                  = js.native
  val action: Action              = js.native
}

object WebExtension {

  /** Firefox's `browser` where there is one, Chrome's `chrome` otherwise. */
  def api: WebExtension =
    (if js.typeOf(js.Dynamic.global.browser) != "undefined" then js.Dynamic.global.browser
     else js.Dynamic.global.chrome).asInstanceOf[WebExtension]
}

@js.native
trait Listeners[F <: js.Function] extends js.Object {
  def addListener(listener: F): Unit = js.native
}

@js.native
trait Runtime extends js.Object {
  def sendMessage(message: String): js.Promise[js.Any] = js.native

  /** `(message, sender, sendResponse) => true`: answering through `sendResponse` after the
    * listener returns, which both browsers support, unlike returning a promise.
    */
  val onMessage: Listeners[js.Function3[js.Any, js.Any, js.Function1[js.Any, Unit], Boolean]] =
    js.native

  val onInstalled: Listeners[js.Function1[js.Any, Unit]] = js.native
  val onStartup: Listeners[js.Function0[Unit]]           = js.native
  def openOptionsPage(): js.Promise[Unit]                = js.native
}

@js.native
trait Storage extends js.Object {
  val local: StorageArea = js.native
}

@js.native
trait StorageArea extends js.Object {
  def get(keys: js.Array[String]): js.Promise[js.Dictionary[js.Any]] = js.native
  def set(items: js.Dictionary[js.Any]): js.Promise[Unit]            = js.native
}

trait PermissionSet extends js.Object {
  val origins: js.Array[String]
}

@js.native
trait PermissionsApi extends js.Object {
  def request(permissions: PermissionSet): js.Promise[Boolean]  = js.native
  def contains(permissions: PermissionSet): js.Promise[Boolean] = js.native
}

trait ContentScript extends js.Object {
  val id: String
  val matches: js.Array[String]
  @JSName("js") val scripts: js.Array[String]
  val runAt: String
}

trait ScriptFilter extends js.Object {
  val ids: js.Array[String]
}

@js.native
trait Scripting extends js.Object {
  def registerContentScripts(scripts: js.Array[ContentScript]): js.Promise[Unit]         = js.native
  def getRegisteredContentScripts(filter: ScriptFilter): js.Promise[js.Array[js.Object]] =
    js.native
  def unregisterContentScripts(filter: ScriptFilter): js.Promise[Unit] = js.native
}

trait TabSpec extends js.Object {
  val url: String
}

@js.native
trait Tabs extends js.Object {
  def create(tab: TabSpec): js.Promise[js.Any] = js.native
}

@js.native
trait Action extends js.Object {
  val onClicked: Listeners[js.Function1[js.Any, Unit]] = js.native
}

/** DOM calls scalajs-dom does not declare. */
@js.native
trait PointHitTesting extends js.Object {
  def elementsFromPoint(x: Double, y: Double): js.Array[dom.Element] = js.native
}

@js.native
@JSGlobal
class TextEncoder() extends js.Object {
  def encode(text: String): Uint8Array = js.native
}

/** The `hidden` attribute, which scalajs-dom does not declare as a property. */
extension (element: dom.Element) {
  def hiddenIs(hidden: Boolean): Unit =
    if hidden then element.setAttribute("hidden", "") else element.removeAttribute("hidden")
}
