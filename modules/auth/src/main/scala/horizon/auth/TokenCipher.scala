package horizon.auth

import javax.crypto.spec.{GCMParameterSpec, SecretKeySpec}
import javax.crypto.{
  AEADBadTagException,
  Cipher
}

import cats.effect.IO
import scodec.bits.ByteVector

/** AES-256-GCM for the one secret this module keeps recoverable rather than hashing: the
  * GHE OAuth access token retained on `session` (spec §5 — "retained, encrypted ...
  * because evaluating permissions *as that user* is the entire point of mirroring GHE").
  * Unlike a session id or an upload token, this has to come back out, which rules out any
  * kind of hash.
  *
  * The key is supplied by the caller — env or KMS, per spec §5 — and never generated or
  * stored here.
  */
final class TokenCipher private (key: SecretKeySpec) {

  /** `nonce || ciphertext || tag`, the layout [[decrypt]] expects back. A fresh random
    * 12-byte nonce every call: GCM's confidentiality guarantee depends on never reusing
    * (key, nonce), and a per-encryption random nonce gets that without coordinating a
    * counter across processes.
    */
  def encrypt(plaintext: ByteVector): IO[ByteVector] =
    RandomTokens.bytes(TokenCipher.NonceBytes).map { nonce =>
      val cipher = Cipher.getInstance(TokenCipher.Transformation)
      cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TokenCipher.TagBits, nonce.toArray))
      nonce ++ ByteVector.view(cipher.doFinal(plaintext.toArray))
    }

  /** Fails rather than throws on a truncated blob or a tag mismatch: a corrupted
    * `encrypted_access_token` is a row to report, not a crash that takes the request
    * down with it.
    */
  def decrypt(sealedBox: ByteVector): Either[TokenCipher.DecryptError, ByteVector] =
    if sealedBox.size <= TokenCipher.NonceBytes then Left(TokenCipher.DecryptError.Truncated)
    else {
      val (nonce, ciphertext) = sealedBox.splitAt(TokenCipher.NonceBytes.toLong)
      try {
        val cipher = Cipher.getInstance(TokenCipher.Transformation)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TokenCipher.TagBits, nonce.toArray))
        Right(ByteVector.view(cipher.doFinal(ciphertext.toArray)))
      } catch case _: AEADBadTagException => Left(TokenCipher.DecryptError.BadTag)
    }
}

object TokenCipher {

  /** AES-256: the width spec §5's retained-token key is validated against at startup. */
  val KeyBytes: Int = 32

  private val NonceBytes: Int = 12 // 96 bits, GCM's recommended nonce length
  private val TagBits: Int    = 128
  private val Transformation  = "AES/GCM/NoPadding"

  enum DecryptError {
    case Truncated
    case BadTag
  }

  /** `key` must be exactly [[KeyBytes]] long. Checked here with `require` rather than
    * threaded through as an `Either`, because this runs once at startup from a
    * configuration value — a wrong-width key should fail loudly before any request
    * reaches it, not surface as a per-request decrypt error.
    */
  def instance(key: ByteVector): TokenCipher = {
    require(key.size == KeyBytes, s"AES-256-GCM needs a $KeyBytes-byte key, got ${key.size}")
    new TokenCipher(SecretKeySpec(key.toArray, "AES"))
  }
}
