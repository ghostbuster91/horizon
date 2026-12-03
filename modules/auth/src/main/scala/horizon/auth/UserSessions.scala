package horizon.auth

import java.time.Instant

import scala.concurrent.duration.*

import cats.effect.{Clock, IO}
import cats.syntax.all.*
import scodec.bits.ByteVector
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.db.Codecs

/** What a validated session cookie resolves to: the GHE identity, the decrypted access
  * token to evaluate permissions as that user (spec §5's whole reason for retaining it),
  * and the scopes it was granted — not re-derived from GHE on every request, since the
  * grant doesn't change within a session's lifetime.
  */
final case class AuthenticatedSession(
    userId: UserId,
    gheLogin: String,
    accessToken: String,
    scopes: List[String],
    expiresAt: Instant
)

/** `session`: server-side, revocable state for a logged-in human (spec §5 — "a session
  * is an opaque 256-bit id ... deliberately not a JWT: we need instant revocation").
  *
  * `cipher` seals the GHE access token on the way in and opens it on the way out; nothing
  * above this class ever sees ciphertext or handles the key. A token is sealed for its own
  * row ([[SealContext.session]]), so it opens only where it was put (ADR 0024).
  */
final class UserSessions private (session: Session[IO], cipher: TokenCipher) {

  def create(
      userId: UserId,
      accessToken: String,
      scopes: List[String],
      ttl: FiniteDuration
  ): IO[SessionToken] =
    for {
      token <- SessionToken.generate
      plain <- IO.fromEither(
                 ByteVector
                   .encodeUtf8(accessToken)
                   .left
                   .map(e => IllegalArgumentException("access token was not valid UTF-8", e))
               )
      sealedToken <- cipher.encrypt(plain, SealContext.session(token.lookupHash, userId))
      now         <- Clock[IO].realTimeInstant
      _           <- session.execute(UserSessionsStatements.insert)(
             (
               token.lookupHash,
               userId,
               sealedToken,
               scopes.mkString(" "),
               now.plusSeconds(ttl.toSeconds)
             )
           )
    } yield token

  /** `None` covers an unknown cookie, a revoked session, an expired one, and a row whose
    * ciphertext fails to decrypt: sealed under a retired key, or for another row or
    * another user. All of them mean "this request is not authenticated", and spec §5's
    * fail-closed posture says collapsing them is correct: none of these should read as
    * "slightly less trusted than valid."
    */
  def authenticate(cookieValue: String): IO[Option[AuthenticatedSession]] =
    SessionToken.fromCookieValue(cookieValue) match {
      case Left(_)      => IO.pure(None)
      case Right(token) =>
        session
          .option(UserSessionsStatements.loadLive)(token.lookupHash)
          .flatMap(_.flatTraverse(toAuthenticated(token, _)))
    }

  private def toAuthenticated(
      token: SessionToken,
      row: SessionRow
  ): IO[Option[AuthenticatedSession]] =
    cipher
      .decrypt(row.encryptedAccessToken, SealContext.session(token.lookupHash, row.userId))
      .map(opened =>
        for {
          plain       <- opened.toOption
          accessToken <- plain.decodeUtf8.toOption
        } yield AuthenticatedSession(
          userId = row.userId,
          gheLogin = row.gheLogin,
          accessToken = accessToken,
          scopes = row.scopes.split(' ').filter(_.nonEmpty).toList,
          expiresAt = row.expiresAt
        )
      )

  /** Idempotent: revoking an already-revoked or unknown cookie is not an error, since a
    * logout the server never saw a session for should still end up logged out.
    */
  def revoke(cookieValue: String): IO[Unit] =
    SessionToken.fromCookieValue(cookieValue) match {
      case Left(_)      => IO.unit
      case Right(token) => session.execute(UserSessionsStatements.revoke)(token.lookupHash).void
    }
}

object UserSessions {

  /** How long a session lasts, however it was made: a browser's cookie and the `hzs_`
    * bearer of `horizon login` alike (ADR 0022).
    *
    * A session is not checked against GHE again once it exists, so this is also how long
    * someone removed from GHE can go on seeing what the session shows them. That is why it
    * is a day and the same for both: the longer of two lifetimes is the one that bounds it.
    */
  val Lifetime: FiniteDuration = 24.hours

  def sql(session: Session[IO], cipher: TokenCipher): UserSessions =
    new UserSessions(session, cipher)
}

private final case class SessionRow(
    userId: UserId,
    gheLogin: String,
    encryptedAccessToken: ByteVector,
    scopes: String,
    expiresAt: Instant
)

private object UserSessionsStatements {

  private val insertEncoder: Encoder[(ByteVector, UserId, ByteVector, String, Instant)] =
    AuthCodecs.byteVectorBytea *: AuthCodecs.userId *: AuthCodecs.byteVectorBytea *: text *: Codecs.instant

  val insert: Command[(ByteVector, UserId, ByteVector, String, Instant)] =
    sql"""INSERT INTO session (token_hash, user_id, encrypted_access_token, scopes, expires_at)
          VALUES ($insertEncoder)""".command

  private val rowDecoder: Decoder[SessionRow] =
    (AuthCodecs.userId *: text *: AuthCodecs.byteVectorBytea *: text *: Codecs.instant).map {
      case (userId, gheLogin, encryptedAccessToken, scopes, expiresAt) =>
        SessionRow(userId, gheLogin, encryptedAccessToken, scopes, expiresAt)
    }

  val loadLive: Query[ByteVector, SessionRow] =
    sql"""SELECT s.user_id, u.ghe_login, s.encrypted_access_token, s.scopes, s.expires_at
            FROM session s JOIN app_user u ON u.id = s.user_id
           WHERE s.token_hash = ${AuthCodecs.byteVectorBytea}
             AND s.revoked_at IS NULL AND s.expires_at > now()"""
      .query(rowDecoder)

  val revoke: Command[ByteVector] =
    sql"""UPDATE session SET revoked_at = now()
          WHERE token_hash = ${AuthCodecs.byteVectorBytea} AND revoked_at IS NULL""".command
}
