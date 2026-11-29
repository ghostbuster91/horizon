package horizon.auth

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import io.circe.{Decoder, Json}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.headers.Accept
import org.http4s.{Headers, MediaType, Method, Request, UrlForm}

/** GHE's answer to a device authorization request (RFC 8628 §3.2). `deviceCode` is the
  * secret half: whoever holds it can poll for the user's token, so it never leaves Horizon
  * ([[DeviceFlow]] seals it into an opaque handle).
  */
final case class GheDeviceCode(
    deviceCode: String,
    userCode: String,
    verificationUri: String,
    expiresIn: FiniteDuration,
    interval: FiniteDuration
)

/** One poll of the token endpoint with a device code (RFC 8628 §3.5). */
enum GheDevicePoll {
  case Pending

  /** The client polled too fast; GHE says how long to wait from now on. */
  case SlowDown(interval: FiniteDuration)
  case Granted(token: GheTokenResponse)
  case Expired
  case Denied

  /** Any other error GHE reports — `device_flow_disabled`, `incorrect_client_credentials`,
    * `incorrect_device_code`, ... — none of which a further poll would fix.
    */
  case Failed(error: String, description: Option[String])
}

/** The device authorization grant against GHE (ADR 0010). It is separate from [[GheOAuth]],
  * whose browser flow has nothing in common with this one apart from the token endpoint and
  * the `/user` lookup, which it reuses. Like that flow, GHE reports every outcome on the
  * token endpoint as HTTP 200 with an `error` field, so the body is what gets decoded.
  */
trait GheDeviceAuth[F[_]] {

  def requestDeviceCode: F[Either[GheOAuthError, GheDeviceCode]]

  def poll(deviceCode: String): F[GheDevicePoll]
}

object GheDeviceAuth {

  val DeviceGrantType: String = "urn:ietf:params:oauth:grant-type:device_code"

  def instance(client: Client[IO], config: GheOAuthConfig): GheDeviceAuth[IO] =
    new GheDeviceAuth[IO] {

      def requestDeviceCode: IO[Either[GheOAuthError, GheDeviceCode]] =
        bodyOf(
          client,
          post(
            config.deviceCodeEndpoint,
            UrlForm("client_id" -> config.clientId, "scope" -> config.scopes.mkString(" "))
          )
        )
          .map(json =>
            json
              .as[GheDeviceCode](using deviceCodeDecoder)
              .leftMap(_ =>
                json
                  .as[(String, Option[String])](using errorDecoder)
                  .fold(
                    failure => GheOAuthError.MalformedResponse(failure.message),
                    (error, description) => GheOAuthError.Rejected(error, description)
                  )
              )
          )

      // No client secret: the device grant is defined for clients that cannot keep one,
      // and GHE does not ask for it.
      def poll(deviceCode: String): IO[GheDevicePoll] =
        bodyOf(
          client,
          post(
            config.tokenEndpoint,
            UrlForm(
              "client_id"   -> config.clientId,
              "device_code" -> deviceCode,
              "grant_type"  -> DeviceGrantType
            )
          )
        ).map(decodePoll)
    }

  /** The JSON body whatever the status: GHE answers the token endpoint's errors with 200 but
    * the device code endpoint's (`device_flow_disabled`, `incorrect_client_credentials`) with
    * 4xx, and the `error` field is what says which. A body that is not JSON at all becomes
    * an object no decoder here accepts, so it surfaces as a malformed response.
    */
  private def bodyOf(client: Client[IO], request: Request[IO]): IO[Json] =
    client.run(request).use(_.as[Json].handleError(_ => Json.obj()))

  private def post(uri: org.http4s.Uri, form: UrlForm): Request[IO] =
    Request[IO](Method.POST, uri)
      .withHeaders(Headers(Accept(MediaType.application.json)))
      .withEntity(form)

  private val deviceCodeDecoder: Decoder[GheDeviceCode] =
    Decoder.forProduct5("device_code", "user_code", "verification_uri", "expires_in", "interval")(
      (deviceCode: String, userCode: String, uri: String, expiresIn: Long, interval: Long) =>
        GheDeviceCode(deviceCode, userCode, uri, expiresIn.seconds, interval.seconds)
    )

  private val tokenDecoder: Decoder[GheTokenResponse] =
    Decoder.forProduct3("access_token", "token_type", "scope")(GheTokenResponse.apply)

  private val errorDecoder: Decoder[(String, Option[String])] =
    Decoder.forProduct2("error", "error_description")((e: String, d: Option[String]) => (e, d))

  private[auth] def decodePoll(json: Json): GheDevicePoll =
    json.as[GheTokenResponse](using tokenDecoder) match {
      case Right(token) => GheDevicePoll.Granted(token)
      case Left(_)      =>
        json.as[(String, Option[String])](using errorDecoder) match {
          case Left(failure)                       => GheDevicePoll.Failed("malformed_response", Some(failure.message))
          case Right(("authorization_pending", _)) => GheDevicePoll.Pending
          case Right(("expired_token", _))         => GheDevicePoll.Expired
          case Right(("access_denied", _))         => GheDevicePoll.Denied
          case Right(("slow_down", _))             =>
            // RFC 8628 §3.5: on slow_down the interval grows by 5 s; GHE also sends the new one.
            GheDevicePoll.SlowDown(
              json.hcursor.get[Long]("interval").toOption.fold(10.seconds)(_.seconds)
            )
          case Right((error, description)) => GheDevicePoll.Failed(error, description)
        }
    }
}
