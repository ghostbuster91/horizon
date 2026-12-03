package horizon.auth

import java.nio.charset.StandardCharsets.US_ASCII
import java.time.Duration

import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import scodec.Codec
import scodec.bits.ByteVector
import scodec.codecs.*
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.kms.KmsClient
import software.amazon.awssdk.services.kms.model.{
  DataKeySpec,
  DecryptRequest,
  GenerateDataKeyRequest
}

/** A new data key, and the form of it that is safe to store. */
final case class GeneratedKey(key: DataKey, wrapped: ByteVector)

/** The master key, as the two things Horizon asks of it (ADR 0024): make a data key and
  * hand it back both plain and wrapped, and unwrap one made earlier.
  *
  * This is envelope encryption. Tokens are sealed with a data key held in memory, because a
  * token is opened on every authenticated request and a call to KMS per request would make
  * KMS part of every request. Only the wrapped data key is stored, and it is unwrapped
  * once per process.
  */
trait KeyWrapping[F[_]] {

  /** [[SessionCipherConfig.master]] of the master behind this. */
  def master: String

  def generate: F[GeneratedKey]

  /** Fails when `wrapped` is not something this master wrapped. */
  def unwrap(wrapped: ByteVector): F[DataKey]
}

object KeyWrapping {

  def instance(config: SessionCipherConfig): Resource[IO, KeyWrapping[IO]] =
    config match {
      case SessionCipherConfig.LocalKey(key)         => Resource.pure(local(key, config.master))
      case SessionCipherConfig.AwsKms(keyId, region) =>
        kmsClient(region).map(awsKms(_, keyId, config.master))
    }

  /** The SDK's synchronous client, driven from `IO.blocking`, as `object-store` drives S3.
    * Credentials are the default chain, which on EC2 is the instance profile. The timeouts
    * bound a KMS that does not answer: a load that hangs would hold the keyring's lock.
    */
  private def kmsClient(region: Option[String]): Resource[IO, KmsClient] =
    Resource.fromAutoCloseable(IO.blocking {
      val builder = KmsClient
        .builder()
        .overrideConfiguration(
          ClientOverrideConfiguration
            .builder()
            .apiCallTimeout(Duration.ofSeconds(20))
            .apiCallAttemptTimeout(Duration.ofSeconds(8))
            .build()
        )
      region.fold(builder)(name => builder.region(Region.of(name))).build()
    })

  /** Sent with both calls. KMS binds it into the wrapped key, so the same context must be
    * given to unwrap it: a key policy can then allow this role to decrypt session cipher
    * keys and nothing else under the same KMS key, and CloudTrail shows what each call was
    * for.
    */
  private[auth] val EncryptionContext: Map[String, String] =
    Map("horizon:purpose" -> "session-cipher-key")

  private[auth] def awsKms(client: KmsClient, keyId: String, name: String): KeyWrapping[IO] =
    new KeyWrapping[IO] {

      val master: String = name

      def generate: IO[GeneratedKey] =
        IO.blocking(
          client.generateDataKey(
            GenerateDataKeyRequest
              .builder()
              .keyId(keyId)
              .keySpec(DataKeySpec.AES_256)
              .encryptionContext(EncryptionContext.asJava)
              .build()
          )
        ).flatMap(response =>
          dataKey(response.plaintext())
            .map(GeneratedKey(_, ByteVector.view(response.ciphertextBlob().asByteArray())))
        )

      /** `keyId` is named although KMS can tell the key from the blob: KMS then refuses a
        * blob wrapped by any other key instead of unwrapping it with whatever key it was.
        */
      def unwrap(wrapped: ByteVector): IO[DataKey] =
        IO.blocking(
          client.decrypt(
            DecryptRequest
              .builder()
              .keyId(keyId)
              .ciphertextBlob(SdkBytes.fromByteArray(wrapped.toArray))
              .encryptionContext(EncryptionContext.asJava)
              .build()
          )
        ).flatMap(response => dataKey(response.plaintext()))

      private def dataKey(plaintext: SdkBytes): IO[DataKey] =
        IO.fromEither(
          DataKey
            .fromBytes(ByteVector.view(plaintext.asByteArray()))
            .leftMap(reason =>
              IllegalStateException(s"KMS returned a data key that is not one: $reason")
            )
        )
    }

  /** A data key wrapped by a key Horizon holds itself: `nonce || ciphertext || tag`,
    * AES-256-GCM under the master, labelled so that nothing else sealed with that key opens
    * as a data key.
    */
  private[auth] def local(masterKey: DataKey, name: String): KeyWrapping[IO] =
    new KeyWrapping[IO] {

      val master: String = name

      def generate: IO[GeneratedKey] =
        (DataKey.generate, RandomTokens.bytes(Aead.NonceBytes)).mapN { (key, nonce) =>
          val sealedKey = Aead.seal(masterKey, nonce, key.bytes, WrappedKeyLabel)
          GeneratedKey(key, wrappedLayout.encode((nonce, sealedKey)).require.bytes)
        }

      def unwrap(wrapped: ByteVector): IO[DataKey] =
        IO.fromEither(
          wrappedLayout
            .decodeValue(wrapped.bits)
            .toEither
            .leftMap(_.messageWithContext)
            .flatMap((nonce, sealedKey) =>
              Aead
                .open(masterKey, nonce, sealedKey, WrappedKeyLabel)
                .toRight("not wrapped by this master key")
            )
            .flatMap(DataKey.fromBytes)
            .leftMap(reason => IllegalStateException(s"cannot unwrap the data key: $reason"))
        )
    }

  private val WrappedKeyLabel: ByteVector =
    ByteVector.view("horizon/session-cipher-key/v1".getBytes(US_ASCII))

  private val wrappedLayout: Codec[(ByteVector, ByteVector)] = bytes(Aead.NonceBytes) :: bytes
}
