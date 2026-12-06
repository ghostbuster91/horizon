package horizon.browser

import scala.concurrent.duration.*

import cats.effect.IO
import cats.effect.std.Dispatcher
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import org.scalajs.dom

/** The options page: where Horizon and GHE are, the host permissions for both, and the
  * session, from the same device flow `horizon login` uses (ADR 0010): GHE shows a code,
  * the person enters it there, and Horizon hands back an `hzs_` bearer.
  */
object Options {

  private final case class DeviceStart(
      user_code: String,
      verification_uri: String,
      interval: Int,
      handle: String
  ) derives Decoder

  private final class Page(
      val horizon: dom.HTMLInputElement,
      val ghe: dom.HTMLInputElement,
      val save: dom.HTMLElement,
      val saved: dom.HTMLElement,
      val session: dom.HTMLElement,
      val signIn: dom.HTMLElement,
      val signOut: dom.HTMLElement,
      val device: dom.HTMLElement
  )

  val run: IO[Nothing] =
    Dispatcher.sequential[IO].use { dispatcher =>
      IO(page).flatMap { page =>
        Settings.load.flatMap(render(page, _)) >> IO {
          page.save.addEventListener("click", (_: dom.Event) => onSave(page, dispatcher))
          page.signIn.addEventListener(
            "click",
            (_: dom.Event) => dispatcher.unsafeRunAndForget(signIn(page))
          )
          page.signOut.addEventListener(
            "click",
            (_: dom.Event) =>
              dispatcher.unsafeRunAndForget(
                Settings.load
                  .map(_.copy(session = None))
                  .flatTap(Settings.save)
                  .flatMap(render(page, _))
              )
          )
        } >> IO.never
      }
    }

  private def page: Page = {
    def byId[A](id: String): A = dom.document.getElementById(id).asInstanceOf[A]
    Page(
      byId("horizon"),
      byId("ghe"),
      byId("save"),
      byId("saved"),
      byId("session"),
      byId("sign-in"),
      byId("sign-out"),
      byId("device")
    )
  }

  private def render(page: Page, settings: Settings): IO[Unit] =
    IO {
      page.horizon.value = settings.horizon.getOrElse("")
      page.ghe.value = settings.ghe.getOrElse("")
      page.session.textContent = settings.session.fold(
        if settings.horizon.isEmpty then "Save Horizon's address to sign in."
        else "Not signed in."
      )(session => s"Signed in as ${session.login}.")
      page.signIn.hiddenIs(settings.horizon.isEmpty || settings.session.isDefined)
      page.signOut.hiddenIs(settings.session.isEmpty)
    }

  /** The click's own listener: the permission prompt has to start here, before anything
    * asynchronous, or the browser no longer counts it as the person's doing.
    */
  private def onSave(page: Page, dispatcher: Dispatcher[IO]): Unit =
    (Origin.parse(page.horizon.value), Origin.parse(page.ghe.value)).tupled match {
      case Left(error)           => page.saved.textContent = error
      case Right((horizon, ghe)) =>
        val prompt = HostAccess.requestNow(List(horizon, ghe))
        dispatcher.unsafeRunAndForget(
          IO.fromPromise(IO.pure(prompt))
            .flatMap {
              case false =>
                IO(page.saved.textContent =
                  "Without access to both sites the extension cannot work."
                )
              case true =>
                for {
                  before <- Settings.load
                  // A session is Horizon's: another Horizon needs another sign-in.
                  after = before.copy(
                            horizon = Some(horizon),
                            ghe = Some(ghe),
                            session = before.session.filter(_ => before.horizon.contains(horizon))
                          )
                  _ <- Settings.save(after)
                  _ <- ContentScripts.register(ghe)
                  _ <- render(page, after)
                  _ <- IO(page.saved.textContent = "Saved. Reload any open GHE tabs.")
                } yield ()
            }
            .handleErrorWith(error =>
              IO(page.saved.textContent = s"Could not save: ${error.getMessage}")
            )
        )
    }

  private def signIn(page: Page): IO[Unit] =
    Settings.load
      .flatMap(settings =>
        settings.horizon.liftTo[IO](new Exception("save Horizon's address first")).flatMap {
          horizon =>
            for {
              start <- post(s"$horizon/auth/device/start", Json.obj())
                         .flatMap(json => IO.fromEither(json.as[DeviceStart]))
              _ <- IO {
                     page.device.hiddenIs(false)
                     page.device.textContent =
                       s"Enter ${start.user_code} at ${start.verification_uri} (opened in a new tab)."
                   }
              _ <- IO.fromPromise(
                     IO(WebExtension.api.tabs.create(new TabSpec {
                       val url = start.verification_uri
                     }))
                   )
              session <- poll(horizon, start.handle, start.interval.seconds)
              latest  <- Settings.load
              after    = latest.copy(session = Some(session))
              _       <- Settings.save(after)
              _       <- IO(page.device.hiddenIs(true))
              _       <- render(page, after)
            } yield ()
        }
      )
      .handleErrorWith(error =>
        IO {
          page.device.hiddenIs(false)
          page.device.textContent = s"Sign-in failed: ${error.getMessage}"
        }
      )

  /** Asks until GHE says yes or no, as often as it allows: `slow_down` stretches the wait. */
  private def poll(horizon: Origin, handle: String, every: FiniteDuration): IO[Session] =
    IO.sleep(every) >> post(s"$horizon/auth/device/poll", Json.obj("handle" -> handle.asJson))
      .flatMap { json =>
        val cursor = json.hcursor
        cursor.get[String]("status").getOrElse("") match {
          case "pending"   => poll(horizon, handle, every)
          case "slow_down" =>
            poll(horizon, handle, cursor.get[Int]("interval").fold(_ => every * 2, _.seconds))
          case "granted" =>
            IO.fromEither(
              (cursor.get[String]("token"), cursor.get[String]("login")).mapN(Session.apply)
            )
          case "expired" => IO.raiseError(new Exception("the code expired; sign in again"))
          case "denied"  => IO.raiseError(new Exception("the sign-in was declined on GHE"))
          case _         =>
            IO.raiseError(
              new Exception(cursor.get[String]("error").getOrElse("GHE refused the sign-in"))
            )
        }
      }

  private def post(url: String, body: Json): IO[Json] =
    HorizonClient.postJson(url, body, Map.empty).flatMap(_.leftMap(new Exception(_)).liftTo[IO])
}
