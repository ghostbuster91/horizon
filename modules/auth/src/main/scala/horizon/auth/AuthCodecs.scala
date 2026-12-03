package horizon.auth

import scodec.bits.ByteVector
import skunk.Codec
import skunk.codec.all.*

/** Skunk codecs for this module's own ids, alongside `horizon.db.Codecs` the same way
  * `horizon.db.Ids` sits alongside `horizon.db.Codecs` — one codec per opaque id, so a
  * `UserId` and an `UploadTokenId` cannot be swapped at a statement's call site without a
  * compile error.
  */
object AuthCodecs {
  val userId: Codec[UserId]               = int8.imap(UserId(_))(_.value)
  val uploadTokenId: Codec[UploadTokenId] = int8.imap(UploadTokenId(_))(_.value)
  val cipherKeyId: Codec[CipherKeyId]     = int4.imap(CipherKeyId(_))(_.value)

  /** `bytea` as a [[ByteVector]] rather than an `Array[Byte]` — every hash and sealed
    * ciphertext this module carries is already one, from [[SessionToken.lookupHash]] to
    * [[TokenCipher.encrypt]]'s output, and converting at the codec boundary means nothing
    * upstream of it has to think about arrays.
    */
  val byteVectorBytea: Codec[ByteVector] = bytea.imap(ByteVector.view)(_.toArray)
}
