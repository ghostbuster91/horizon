package horizon.api.http

import io.circe.syntax.*
import io.circe.{Decoder, Json}
import org.http4s.HttpRoutes
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import zio.Task
import zio.interop.catz.*

import horizon.api.{AppResources, Bridge}
import horizon.auth.{DeviceFlow, DevicePollResult, LoginError}

/** ADR 0010's editor login over HTTP: `horizon login` starts a device authorization here and
  * polls until the user has approved it in a browser, then keeps the returned `hzs_` bearer.
  *
  *   - `POST /auth/device/start` → `{user_code, verification_uri, interval, expires_in,
  *     handle}` (seconds), or 502 with `{error}` when GHE refuses (most often: the OAuth app
  *     does not have device flow enabled).
  *   - `POST /auth/device/poll {handle}` → `{status}`, one of `pending`, `slow_down` (with a
  *     new `interval`), `expired`, `denied`, `failed` (with `error`), or `granted` (with
  *     `token` and `login`). Always 200 so the client reads one shape.
  */
object DeviceLoginRoutes {

  private final case class PollRequest(handle: String)

  private given Decoder[PollRequest] = Decoder.forProduct1("handle")(PollRequest.apply)

  private val dsl = Http4sDsl[Task]
  import dsl.*

  def routes(resources: AppResources): HttpRoutes[Task] =
    HttpRoutes.of[Task] {
      case POST -> Root / "auth" / "device" / "start" =>
        run(resources)(_.start).flatMap {
          case Right(start) =>
            Ok(
              Json.obj(
                "user_code"        -> start.userCode.asJson,
                "verification_uri" -> start.verificationUri.asJson,
                "interval"         -> start.interval.toSeconds.asJson,
                "expires_in"       -> start.expiresIn.toSeconds.asJson,
                "handle"           -> start.handle.asJson
              )
            )
          case Left(error) => BadGateway(Json.obj("error" -> describe(error).asJson))
        }

      case req @ POST -> Root / "auth" / "device" / "poll" =>
        req.as[PollRequest].flatMap(body => run(resources)(_.poll(body.handle))).flatMap { result =>
          Ok(pollJson(result))
        }
    }

  private def run[A](resources: AppResources)(
      use: DeviceFlow => cats.effect.IO[A]
  ): Task[A] =
    Bridge.task(
      resources.pool.use(session =>
        use(
          DeviceFlow.instance(
            resources.gheDeviceAuth,
            resources.gheOAuth,
            session,
            resources.sessionCipher
          )
        )
      )
    )(using resources.ioRuntime)

  private def status(name: String, fields: (String, Json)*): Json =
    Json.obj(("status" -> name.asJson) +: fields*)

  private def pollJson(result: DevicePollResult): Json = result match {
    case DevicePollResult.Pending            => status("pending")
    case DevicePollResult.SlowDown(interval) =>
      status("slow_down", "interval" -> interval.toSeconds.asJson)
    case DevicePollResult.Expired               => status("expired")
    case DevicePollResult.Denied                => status("denied")
    case DevicePollResult.Failed(detail)        => status("failed", "error" -> detail.asJson)
    case DevicePollResult.Granted(token, login) =>
      status("granted", "token" -> token.bearerValue.asJson, "login" -> login.asJson)
  }

  private def describe(error: LoginError): String = error match {
    case LoginError.UnknownOrExpiredState => "device authorization expired"
    case LoginError.Rejected(err, desc)   =>
      s"GHE refused the device authorization: $err${desc.fold("")(d => s" ($d)")}"
    case LoginError.ProviderError(detail) => s"GHE device authorization failed: $detail"
  }
}
