package horizon.api.http

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import org.http4s.{DecodeFailure, HttpRoutes, Request, Response}
import zio.Task
import zio.interop.catz.*

import horizon.api.{AppResources, Bridge, RateLimiter}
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

  final case class RateLimiters(
      startPerClient: RateLimiter[IO, String],
      startGlobal: RateLimiter[IO, Unit],
      pollPerClient: RateLimiter[IO, String]
  )

  object RateLimiters {
    val unlimited: RateLimiters =
      RateLimiters(
        startPerClient = RateLimiter.unlimited,
        startGlobal = RateLimiter.unlimited,
        pollPerClient = RateLimiter.unlimited
      )

    def default: IO[RateLimiters] =
      for {
        startPerClient <- RateLimiter.instance[String](permitsPerMinute = 15, burst = 5)
        startGlobal    <- RateLimiter.instance[Unit](permitsPerMinute = 60, burst = 20)
        pollPerClient  <- RateLimiter.instance[String](permitsPerMinute = 60, burst = 15)
      } yield RateLimiters(startPerClient, startGlobal, pollPerClient)
  }

  private final case class PollRequest(handle: String)

  private given Decoder[PollRequest] = Decoder.forProduct1("handle")(PollRequest.apply)

  private val dsl = Http4sDsl[Task]
  import dsl.*

  def routes(
      resources: AppResources,
      rateLimiters: RateLimiters = RateLimiters.unlimited
  ): HttpRoutes[Task] =
    HttpRoutes.of[Task] {
      case req @ POST -> Root / "auth" / "device" / "start" =>
        val client = clientKey(req)
        allowStart(resources, rateLimiters, client).flatMap {
          case false => throttled
          case true  =>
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
        }

      case req @ POST -> Root / "auth" / "device" / "poll" =>
        val client = clientKey(req)
        Bridge.task(rateLimiters.pollPerClient.allow(client))(using resources.dispatcher).flatMap {
          case false => throttled
          case true  =>
            req.attemptAs[PollRequest].value.flatMap {
              case Left(_: DecodeFailure) =>
                BadRequest(Json.obj("error" -> "expected JSON body with handle".asJson))
              case Right(body) =>
                run(resources)(_.poll(body.handle)).flatMap(result => Ok(pollJson(result)))
            }
        }
    }

  private def clientKey(req: Request[Task]): String =
    req.remoteAddr.map(_.toUriString).getOrElse("unknown")

  private def allowStart(
      resources: AppResources,
      rateLimiters: RateLimiters,
      client: String
  ): Task[Boolean] =
    Bridge.task(
      rateLimiters.startPerClient.allow(client).flatMap {
        case false => IO.pure(false)
        case true  => rateLimiters.startGlobal.allow(())
      }
    )(using resources.dispatcher)

  private def throttled: Task[Response[Task]] =
    TooManyRequests(Json.obj("error" -> "rate limit exceeded; try again shortly".asJson))

  private def run[A](resources: AppResources)(
      use: DeviceFlow => cats.effect.IO[A]
  ): Task[A] =
    Bridge.task(
      use(
        DeviceFlow.instance(
          resources.gheDeviceAuth,
          resources.gheOAuth,
          resources.pool,
          resources.sessionCipher
        )
      )
    )(using resources.dispatcher)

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
