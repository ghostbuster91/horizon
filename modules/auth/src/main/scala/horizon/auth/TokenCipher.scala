package horizon.auth

import java.nio.charset.StandardCharsets.US_ASCII

import cats.effect.IO
import cats.syntax.all.*
import scodec.bits.*
import scodec.codecs.*
import scodec.{Attempt, Codec}

/** What a sealed box belongs to. It goes into AES-GCM's associated data, so a box opens
  * only for the context it was sealed with (ADR 0024).
  *
  * Without it a ciphertext is valid wherever it is put: whoever can write to `session`
  * could copy another user's sealed GHE token into a session of their own, and Horizon
  * would then ask GHE as that user. The label keeps the two kinds of box apart as well, so
  * a sealed token is never accepted as a device handle or the reverse.
  */
opaque type SealContext = ByteVector

object SealContext {

  private def label(name: String): ByteVector = ByteVector.view(name.getBytes(US_ASCII))

  /** The GHE access token of the `session` row keyed by `tokenHash`, belonging to `user`.
    *
    * The user is part of it because `RepoGrants` caches GHE's answer per user: a row whose
    * `user_id` was changed must stop authenticating, not be served that user's grants.
    */
  def session(tokenHash: ByteVector, user: UserId): SealContext =
    label("horizon/session/v1") ++ tokenHash ++ ByteVector.fromLong(user.value)

  /** A device-login handle ([[DeviceFlow]]), which lives in no row. */
  val deviceHandle: SealContext = label("horizon/device-handle/v1")

  extension (context: SealContext) private[auth] def associatedData: ByteVector = context
}

/** A sealed box as it is stored: `0x01 || key id || nonce || ciphertext || tag`.
  *
  * The key id is what makes rotation possible: a box says which data key opens it, so old
  * and new keys can be in use at once. The leading byte is the layout's version.
  */
private[auth] final case class SealedBox(
    keyId: CipherKeyId,
    nonce: ByteVector,
    ciphertext: ByteVector
)

private[auth] object SealedBox {

  private val FormatVersion: ByteVector = hex"01"

  private val keyId: Codec[CipherKeyId] = int32.xmap(CipherKeyId(_), _.value)

  /** Version and key id: what says how to open the rest. Authenticated along with the
    * context, so neither can be changed to make a box mean something else.
    */
  val header: Codec[CipherKeyId] = constant(FormatVersion) ~> keyId

  val codec: Codec[SealedBox] = (header :: bytes(Aead.NonceBytes) :: bytes).as[SealedBox]
}

/** AES-256-GCM for the secrets this module keeps recoverable rather than hashing: the GHE
  * OAuth access token retained on `session` (spec §5 — "retained, encrypted ... because
  * evaluating permissions *as that user* is the entire point of mirroring GHE"), and the
  * device code inside a login handle. Unlike a session id or an upload token, these have to
  * come back out, which rules out any kind of hash.
  *
  * It holds no key of its own. [[CipherKeys]] supplies the keyring: the newest key seals,
  * and a box is opened with whichever key it names.
  */
final class TokenCipher private (keys: CipherKeys[IO]) {

  /** A [[SealedBox]] under the keyring's primary key, bound to `context`. */
  def encrypt(plaintext: ByteVector, context: SealContext): IO[ByteVector] =
    (keys.current, RandomTokens.bytes(Aead.NonceBytes)).mapN { (keyring, nonce) =>
      val sealedText =
        Aead.seal(keyring.primaryKey, nonce, plaintext, TokenCipher.aad(keyring.primary, context))
      SealedBox.codec.encode(SealedBox(keyring.primary, nonce, sealedText)).require.bytes
    }

  /** Fails rather than throws: a corrupted or misplaced `encrypted_access_token` is a
    * session that does not authenticate, not a crash that takes the request down with it.
    *
    * A box naming a key the keyring does not have is most likely sealed by another replica
    * that saw a rotation first, so the keys are looked up once more before giving up.
    */
  def decrypt(
      sealedBox: ByteVector,
      context: SealContext
  ): IO[Either[TokenCipher.DecryptError, ByteVector]] =
    SealedBox.codec.decodeValue(sealedBox.bits) match {
      case Attempt.Failure(_)      => IO.pure(Left(TokenCipher.DecryptError.Malformed))
      case Attempt.Successful(box) =>
        keyFor(box.keyId).map {
          case None      => Left(TokenCipher.DecryptError.UnknownKey(box.keyId))
          case Some(key) =>
            Aead
              .open(key, box.nonce, box.ciphertext, TokenCipher.aad(box.keyId, context))
              .toRight(TokenCipher.DecryptError.BadTag)
        }
    }

  private def keyFor(id: CipherKeyId): IO[Option[DataKey]] =
    keys.current.flatMap { keyring =>
      keyring.key(id) match {
        case None  => keys.refreshed.map(_.key(id))
        case found => IO.pure(found)
      }
    }
}

object TokenCipher {

  enum DecryptError {

    /** Not a sealed box at all: too short, or another layout version. */
    case Malformed

    /** Sealed with a key that is gone, or that belongs to another master. */
    case UnknownKey(id: CipherKeyId)

    /** Changed since it was sealed, or sealed for another context. */
    case BadTag
  }

  def instance(keys: CipherKeys[IO]): TokenCipher = new TokenCipher(keys)

  private def aad(keyId: CipherKeyId, context: SealContext): ByteVector =
    SealedBox.header.encode(keyId).require.bytes ++ context.associatedData
}
