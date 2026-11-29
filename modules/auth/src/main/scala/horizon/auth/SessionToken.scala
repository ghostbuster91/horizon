package horizon.auth

import cats.effect.IO
import scodec.bits.ByteVector

/** The bearer value spec §5 puts in the session cookie: 256 bits of CSPRNG output,
  * base64url-encoded for `Set-Cookie`. [[lookupHash]] is what actually goes into
  * `session.token_hash` — see the migration's comment on that column for why a fast hash
  * is the right call for a value this high-entropy, unlike the Argon2 treatment
  * `UploadTokens` gives a lower-entropy, longer-lived secret.
  */
final case class SessionToken private (cookieValue: String, private val raw: ByteVector) {
  def lookupHash: ByteVector = Sha256.of(raw)

  /** The same session as an `Authorization: Bearer` value, for clients without a cookie jar
    * (ADR 0010's editor login). The prefix is what tells a human's session apart from CI's
    * bearer credentials, which are never prefixed this way.
    */
  def bearerValue: String = SessionToken.BearerPrefix + cookieValue
}

object SessionToken {

  /** 256 bits — the width spec §5 names explicitly. */
  val Bytes: Int = 32

  val BearerPrefix: String = "hzs_"

  /** The cookie value inside a bearer that carries a session, or `None` for any other bearer. */
  def sessionFromBearer(bearer: String): Option[String] =
    Option.when(bearer.startsWith(BearerPrefix))(bearer.drop(BearerPrefix.length))

  def generate: IO[SessionToken] =
    RandomTokens.bytes(Bytes).map(raw => SessionToken(RandomTokens.encode(raw), raw))

  /** Rehydrates a token from the cookie value a request presented, to hash and look up —
    * storage never holds the raw bytes to recover, only ever [[lookupHash]].
    */
  def fromCookieValue(value: String): Either[String, SessionToken] =
    RandomTokens
      .decode(value)
      .filterOrElse(_.size == Bytes, s"a session token is $Bytes bytes")
      .map(raw => SessionToken(value, raw))
}
