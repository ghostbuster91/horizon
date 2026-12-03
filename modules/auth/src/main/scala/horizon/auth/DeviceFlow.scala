package horizon.auth

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant

import scala.concurrent.duration.*

import cats.effect.{Clock, IO, Resource}
import cats.syntax.all.*
import scodec.bits.ByteVector
import skunk.Session

/** What `horizon login` shows the user and keeps polling with. `handle` is opaque to the
  * client: it is GHE's device code sealed with the session cipher, so the CLI can poll
  * Horizon without ever holding a credential it could redeem with GHE itself.
  */
final case class DeviceStart(
    userCode: String,
    verificationUri: String,
    interval: FiniteDuration,
    expiresIn: FiniteDuration,
    handle: String
)

enum DevicePollResult {
  case Pending
  case SlowDown(interval: FiniteDuration)
  case Expired
  case Denied

  /** An unreadable handle, or an error from GHE that no further poll fixes. */
  case Failed(detail: String)
  case Granted(token: SessionToken, login: String)
}

/** ADR 0010's editor login: the device authorization grant, with Horizon as the party talking
  * to GHE, ending in an ordinary `session` row, the same kind [[LoginFlow]] creates for a
  * browser. Only the token's transport differs: it is handed to the CLI as a bearer
  * ([[SessionToken.bearerValue]]) instead of being set as a cookie.
  *
  * Stateless between `start` and `poll`: everything a poll needs travels in the sealed
  * handle, so there is no pending-login table to expire and any api replica can answer.
  */
final class DeviceFlow private (
    device: GheDeviceAuth[IO],
    oauth: GheOAuth[IO],
    sessions: Resource[IO, Session[IO]],
    cipher: TokenCipher,
    sessionTtl: FiniteDuration
) {

  def start: IO[Either[LoginError, DeviceStart]] =
    device.requestDeviceCode.flatMap {
      case Left(GheOAuthError.Rejected(error, description)) =>
        IO.pure(Left(LoginError.Rejected(error, description)))
      case Left(GheOAuthError.MalformedResponse(detail)) =>
        IO.pure(Left(LoginError.ProviderError(detail)))
      case Right(code) =>
        for {
          now    <- Clock[IO].realTimeInstant
          handle <-
            DeviceFlow.seal(cipher, now.plusSeconds(code.expiresIn.toSeconds), code.deviceCode)
        } yield Right(
          DeviceStart(code.userCode, code.verificationUri, code.interval, code.expiresIn, handle)
        )
    }

  def poll(handle: String): IO[DevicePollResult] =
    (Clock[IO].realTimeInstant, DeviceFlow.open(cipher, handle)).flatMapN { (now, opened) =>
      opened match {
        case None                                             => IO.pure(DevicePollResult.Failed("unrecognized handle"))
        case Some((expiresAt, _)) if !now.isBefore(expiresAt) => IO.pure(DevicePollResult.Expired)
        case Some((_, deviceCode))                            =>
          device.poll(deviceCode).flatMap {
            case GheDevicePoll.Pending              => IO.pure(DevicePollResult.Pending)
            case GheDevicePoll.SlowDown(interval)   => IO.pure(DevicePollResult.SlowDown(interval))
            case GheDevicePoll.Expired              => IO.pure(DevicePollResult.Expired)
            case GheDevicePoll.Denied               => IO.pure(DevicePollResult.Denied)
            case GheDevicePoll.Failed(error, descr) =>
              IO.pure(DevicePollResult.Failed(descr.fold(error)(d => s"$error ($d)")))
            case GheDevicePoll.Granted(token) => issueSession(token)
          }
      }
    }

  private def issueSession(token: GheTokenResponse): IO[DevicePollResult] =
    for {
      viewer <- oauth.fetchViewer(token.accessToken)
      // Comma-separated in the token response, as in the browser flow (see LoginFlow).
      scopes = token.scope.split(',').filter(_.nonEmpty).toList
      // Acquire a DB session only after all outbound GHE calls have completed.
      session <- sessions.use { db =>
                   for {
                     userId  <- AppUsers.sql(db).upsert(viewer.id, viewer.login)
                     created <- UserSessions
                                  .sql(db, cipher)
                                  .create(userId, token.accessToken, scopes, sessionTtl)
                   } yield created
                 }
    } yield DevicePollResult.Granted(session, viewer.login)
}

object DeviceFlow {

  /** Longer than a browser session's week: re-running `horizon login` is more friction than
    * re-clicking a login link, and the session is just as revocable (`POST /logout`).
    */
  val DefaultSessionTtl: FiniteDuration = 30.days

  def instance(
      device: GheDeviceAuth[IO],
      oauth: GheOAuth[IO],
      sessions: Resource[IO, Session[IO]],
      cipher: TokenCipher,
      sessionTtl: FiniteDuration = DefaultSessionTtl
  ): DeviceFlow =
    new DeviceFlow(
      device,
      oauth,
      sessions,
      cipher,
      sessionTtl
    )

  // The cipher also seals GHE access tokens in `session`. A handle is sealed for
  // `SealContext.deviceHandle`, so neither kind of sealed box opens as the other.
  private def seal(cipher: TokenCipher, expiresAt: Instant, deviceCode: String): IO[String] =
    cipher
      .encrypt(
        ByteVector.view(s"${expiresAt.getEpochSecond}\n$deviceCode".getBytes(UTF_8)),
        SealContext.deviceHandle
      )
      .map(RandomTokens.encode)

  private def open(cipher: TokenCipher, handle: String): IO[Option[(Instant, String)]] =
    RandomTokens.decode(handle).toOption.flatTraverse { sealedBox =>
      cipher.decrypt(sealedBox, SealContext.deviceHandle).map { opened =>
        for {
          plain  <- opened.toOption
          text   <- plain.decodeUtf8.toOption
          parsed <- text.split('\n') match {
                      case Array(epoch, code) if code.nonEmpty =>
                        epoch.toLongOption.map(e => (Instant.ofEpochSecond(e), code))
                      case _ => None
                    }
        } yield parsed
      }
    }
}
