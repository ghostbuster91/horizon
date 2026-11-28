package horizon.auth

import java.security.SecureRandom
import java.util.Base64

import cats.effect.IO
import scodec.bits.ByteVector

/** Random bearer tokens, shared by everything in this module that hands one out: the
  * session cookie ([[SessionToken]]), the PKCE code_verifier and OAuth `state`
  * ([[Pkce]], `LoginFlow`), and the raw upload-token secret (`UploadTokens`). One
  * `SecureRandom` instance, reused — it reseeds itself, so constructing a fresh one per
  * call buys nothing and costs a syscall.
  */
object RandomTokens {

  private val random = SecureRandom()

  /** `n` bytes of CSPRNG output. Wrapped in `IO` because, unlike everything else this
    * module computes, it is not a pure function of its input — the whole point is that it
    * is different every time.
    */
  def bytes(n: Int): IO[ByteVector] =
    IO {
      val buffer = new Array[Byte](n)
      random.nextBytes(buffer)
      ByteVector.view(buffer)
    }

  /** Base64url, no padding: the alphabet RFC 7636 wants for a code_verifier, and a
    * cookie-safe encoding for everything else here.
    */
  def encode(value: ByteVector): String =
    Base64.getUrlEncoder.withoutPadding.encodeToString(value.toArray)

  /** The JDK decoder tolerates missing padding on the way in even though its encoder
    * never emits it, so this is the exact inverse of [[encode]] despite looking
    * asymmetric.
    */
  def decode(value: String): Either[String, ByteVector] =
    try Right(ByteVector.view(Base64.getUrlDecoder.decode(value)))
    catch case e: IllegalArgumentException => Left(s"not valid base64url: ${e.getMessage}")
}
