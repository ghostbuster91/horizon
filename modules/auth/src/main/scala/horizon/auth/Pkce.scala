package horizon.auth

import java.security.MessageDigest

import cats.effect.IO

/** RFC 7636 PKCE, the defense spec §5's "authorization code + PKCE" names alongside GHE
  * OAuth: a code_verifier generated here and never sent until the token exchange, so an
  * authorization code intercepted off the redirect is useless without it.
  */
object Pkce {

  /** 32 bytes of CSPRNG output, base64url-encoded: 43 characters, inside RFC 7636's
    * 43-128 character window and drawn entirely from its unreserved-character alphabet.
    */
  def generateVerifier: IO[String] = RandomTokens.bytes(32).map(RandomTokens.encode)

  /** The `S256` transform. GHE sees only this, derived one-way from the verifier, until
    * the token exchange presents the verifier itself — plain-text transmission of the
    * challenge would make it as interceptable as the code it exists to protect.
    */
  def challengeFor(verifier: String): String = {
    val digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes("UTF-8"))
    RandomTokens.encode(scodec.bits.ByteVector.view(digest))
  }
}
