package horizon.auth

import java.security.MessageDigest

import scodec.bits.ByteVector

/** The one plain SHA-256 this module needs in more than one place: a fast, one-way
  * lookup key over a value that is already high-entropy ([[SessionToken.lookupHash]],
  * the upload token's `token_lookup`). Not for anything Argon2 is for — see
  * [[Argon2Hasher]]'s own comment on that distinction.
  */
private[auth] object Sha256 {
  def of(value: ByteVector): ByteVector =
    ByteVector.view(MessageDigest.getInstance("SHA-256").digest(value.toArray))
}
