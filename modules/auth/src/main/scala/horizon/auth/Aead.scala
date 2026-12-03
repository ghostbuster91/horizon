package horizon.auth

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.{GCMParameterSpec, SecretKeySpec}

import cats.effect.IO
import scodec.bits.ByteVector

/** An AES-256 key: a data key that seals tokens, or the local master key that wraps data
  * keys when there is no KMS ([[KeyWrapping]]).
  *
  * A class of its own so that a key cannot be passed where a ciphertext or a nonce is
  * meant, and so that printing one, in a log line or a failed assertion, prints nothing.
  */
final class DataKey private (val bytes: ByteVector) {
  private[auth] def spec: SecretKeySpec = SecretKeySpec(bytes.toArray, "AES")

  override def toString: String = "DataKey(<redacted>)"
}

object DataKey {

  val Bytes: Int = 32

  def fromBytes(bytes: ByteVector): Either[String, DataKey] =
    Either.cond(
      bytes.size == Bytes,
      new DataKey(bytes),
      s"an AES-256 key is $Bytes bytes, got ${bytes.size}"
    )

  private[auth] def generate: IO[DataKey] = RandomTokens.bytes(Bytes).map(new DataKey(_))
}

/** AES-256-GCM, the one authenticated cipher this module uses, for sealed boxes
  * ([[TokenCipher]]) and for wrapping data keys under a local master ([[KeyWrapping]]).
  *
  * `aad` is authenticated but not encrypted: [[open]] succeeds only when given the bytes
  * [[seal]] was given. That is what binds a ciphertext to where it belongs.
  */
private[auth] object Aead {

  /** 96 bits, GCM's recommended nonce length. Random per encryption: GCM's guarantees
    * depend on never reusing a (key, nonce) pair, and a random nonce gets that without a
    * counter shared across processes.
    */
  val NonceBytes: Int = 12

  private val TagBits: Int   = 128
  private val Transformation = "AES/GCM/NoPadding"

  /** `ciphertext || tag`. */
  def seal(key: DataKey, nonce: ByteVector, plaintext: ByteVector, aad: ByteVector): ByteVector = {
    val cipher = Cipher.getInstance(Transformation)
    cipher.init(Cipher.ENCRYPT_MODE, key.spec, GCMParameterSpec(TagBits, nonce.toArray))
    cipher.updateAAD(aad.toArray)
    ByteVector.view(cipher.doFinal(plaintext.toArray))
  }

  /** `None` for anything that is not exactly what [[seal]] made with this key, nonce and
    * `aad`: a changed byte, a missing tag, another key, another `aad`.
    */
  def open(
      key: DataKey,
      nonce: ByteVector,
      ciphertext: ByteVector,
      aad: ByteVector
  ): Option[ByteVector] =
    try {
      val cipher = Cipher.getInstance(Transformation)
      cipher.init(Cipher.DECRYPT_MODE, key.spec, GCMParameterSpec(TagBits, nonce.toArray))
      cipher.updateAAD(aad.toArray)
      Some(ByteVector.view(cipher.doFinal(ciphertext.toArray)))
    } catch case _: GeneralSecurityException => None
}
