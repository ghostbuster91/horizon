package horizon.browser

import scala.scalajs.js
import scala.scalajs.js.annotation.JSName

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, SyncIO}
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*

/** The extension's background (a service worker in Chrome, a background page in Firefox):
  * the one place the session is used. It sends a content script's queries to Horizon, and
  * keeps the content script registered for the GHE the options page named.
  *
  * Its listeners are added while the script is first evaluated, synchronously: a stopped
  * service worker is woken by the event it missed, which only reaches a listener that is
  * there by the time evaluation ends.
  */
object Background {

  val start: SyncIO[Unit] = QueryHashes.live.flatMap { hashes =>
    SyncIO {
      val api = WebExtension.api
      api.runtime.onMessage.addListener { (message, sender, respond) =>
        handle(hashes, message, sender).unsafeRunAsync {
          case Right(answer) => respond(answer.asJson.noSpaces)
          case Left(error)   => respond((Answer.Failed(error.getMessage): Answer).asJson.noSpaces)
        }
        true
      }
      api.runtime.onInstalled.addListener(_ => ContentScripts.sync.unsafeRunAndForget())
      api.runtime.onStartup.addListener(() => ContentScripts.sync.unsafeRunAndForget())
      api.tabs.onUpdated.addListener { (tabId, change, tab) =>
        if change.status.toOption.contains("complete") then
          tab.url.toOption.traverse_(ContentScripts.ensureRunning(tabId, _)).unsafeRunAndForget()
      }
      api.action.onClicked.addListener(_ => openOptions.unsafeRunAndForget())
    }
  }

  private def handle(hashes: QueryHashes, message: js.Any, sender: js.Any): IO[Answer] =
    Settings.load.flatMap { settings =>
      (message: Any) match {
        case _ if !fromGhe(settings, sender) =>
          IO.pure(Answer.Failed("this page is not the GHE the extension is set up for"))
        case text: String =>
          decode[ToBackground](text) match {
            case Right(ToBackground.Query(operation, variables)) =>
              HorizonClient.run(hashes, settings, operation, variables)
            case Right(ToBackground.OpenOptions) => openOptions.as(Answer.Data(Json.Null))
            case Left(error)                     => IO.pure(Answer.Failed(s"unreadable message: $error"))
          }
        case _ => IO.pure(Answer.Failed("not a Horizon message"))
      }
    }

  /** Only a page of the configured GHE may spend the session: the content script is
    * registered for its host on any port, the session is for its origin exactly.
    */
  private def fromGhe(settings: Settings, sender: js.Any): Boolean =
    sender
      .asInstanceOf[js.Dynamic]
      .url
      .asInstanceOf[js.UndefOr[String]]
      .toOption
      .exists(settings.isGhePage)

  private val openOptions: IO[Unit] = IO.fromPromise(IO(WebExtension.api.runtime.openOptionsPage()))
}

/** The content script, registered at run time for the one GHE origin the options page
  * names, so the extension holds no permission for any other site.
  *
  * A browser may keep the registration and never act on it (seen on a company-managed
  * Chrome: registered, permitted, injectable on request, yet never injected on load). So
  * the background also injects the same files into a GHE tab once it has loaded, unless
  * the content script already runs there; `content-start.js` starts it once, whichever of
  * the two arrives first.
  */
object ContentScripts {

  private val Id: String = "horizon-ghe"

  private val Scripts: List[String] = List("horizon.js", "content-start.js")

  /** Answers, from inside a tab, whether the content script already runs there. */
  private val Probe: List[String] = List("content-probe.js")

  /** Never fails: a tab that closed, or a page the browser will not let an extension
    * script, is one the content script cannot run in either way.
    */
  def ensureRunning(tabId: Int, url: String): IO[Unit] =
    Settings.load
      .flatMap { settings =>
        inject(tabId, Probe)
          .flatMap { results =>
            // Widened to `Any` first, as `handle` does with a message: to the compiler a
            // `js.Any` is never a `Boolean`, though at run time `true` is one.
            val running = results.headOption.flatMap(_.result.toOption).exists { answer =>
              (answer: Any) match {
                case started: Boolean => started
                case _                => false
              }
            }
            inject(tabId, Scripts).void.unlessA(running)
          }
          .whenA(settings.isGhePage(url))
      }
      .handleError(_ => ())

  private def inject(tab: Int, scripts: List[String]): IO[List[InjectionResult]] = {
    val injection = new ScriptInjection {
      val target = new InjectionTarget { val tabId = tab }
      val files  = js.Array(scripts*)
    }
    IO.fromPromise(IO(WebExtension.api.scripting.executeScript(injection))).map(_.toList)
  }

  /** Registers it again from the stored settings, for a browser that does not keep
    * registrations across restarts.
    */
  val sync: IO[Unit] = Settings.load.flatMap(_.ghe.traverse_(register))

  def register(ghe: Origin): IO[Unit] = {
    val scripting = WebExtension.api.scripting
    val ids       = new ScriptFilter { val ids = js.Array(Id) }
    val script    = new ContentScript {
      val id                    = Id
      val matches               = js.Array(Origin.pattern(ghe))
      @JSName("js") val scripts = js.Array(Scripts*)
      val runAt                 = "document_idle"
    }
    for {
      existing <- IO.fromPromise(IO(scripting.getRegisteredContentScripts(ids)))
      _        <- IO.fromPromise(IO(scripting.unregisterContentScripts(ids))).whenA(existing.nonEmpty)
      granted  <- HostAccess.granted(List(ghe))
      _        <- IO.fromPromise(IO(scripting.registerContentScripts(js.Array(script)))).whenA(granted)
    } yield ()
  }
}

object HostAccess {

  private def set(wanted: List[Origin]): PermissionSet =
    new PermissionSet { val origins = js.Array(wanted.map(Origin.pattern)*) }

  def granted(origins: List[Origin]): IO[Boolean] =
    IO.fromPromise(IO(WebExtension.api.permissions.contains(set(origins))))

  /** Must be called from within a click's own listener, synchronously: a browser grants a
    * permission prompt only to a user gesture it can still see. So this is not an `IO`.
    */
  def requestNow(origins: List[Origin]): js.Promise[Boolean] =
    WebExtension.api.permissions.request(set(origins))
}
