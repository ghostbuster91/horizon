package horizon.auth

import java.nio.charset.StandardCharsets.US_ASCII

import cats.syntax.all.*
import ciris.*
import scodec.bits.ByteVector

/** Which master key wraps the session cipher's data keys (ADR 0024). */
enum SessionCipherConfig {

  /** AWS KMS: `keyId` is a key id, key ARN, alias name or alias ARN. The master key never
    * leaves KMS, and Horizon is given nothing secret to hold: the process asks KMS with the
    * AWS credentials of the instance it runs on. `region` is where the key is; without it
    * the SDK's own chain decides (`AWS_REGION`, then the instance's region).
    */
  case AwsKms(keyId: String, region: Option[String])

  /** No KMS: the master key itself, from `HORIZON_SESSION_CIPHER_KEY`. For development and
    * for deployments outside AWS, where the key is as safe as the environment it is in.
    */
  case LocalKey(key: DataKey)

  /** What `session_cipher_key.master` says for keys this master wrapped. A process loads
    * the rows that carry its own master's name and ignores the rest, so the name has to
    * change when the master does.
    *
    * For a local key that is a fingerprint of it, which gives a changed
    * `HORIZON_SESSION_CIPHER_KEY` a keyring of its own rather than rows it cannot unwrap.
    * The fingerprint is a hash of a 256-bit random key under a label of its own: it says
    * nothing about the key and matches no other hash of it.
    */
  def master: String = this match {
    case AwsKms(keyId, _) => s"aws-kms:$keyId"
    case LocalKey(key)    =>
      val label = ByteVector.view("horizon/local-master/v1".getBytes(US_ASCII))
      s"local:${Sha256.of(label ++ key.bytes).take(8).toHex}"
  }
}

object SessionCipherConfig {

  /** Exactly one of `HORIZON_SESSION_CIPHER_KMS_KEY_ID` (with an optional
    * `HORIZON_SESSION_CIPHER_KMS_REGION`) and `HORIZON_SESSION_CIPHER_KEY` (base64 of 32
    * bytes). Both, neither, or a region with no KMS key are refused: a setting that would
    * be ignored was set by someone who expected it to be used.
    */
  def fromEnv: ConfigValue[Effect, SessionCipherConfig] =
    (
      env("HORIZON_SESSION_CIPHER_KMS_KEY_ID").option,
      env("HORIZON_SESSION_CIPHER_KMS_REGION").option,
      env("HORIZON_SESSION_CIPHER_KEY").secret.map(_.value).option
    ).parTupled.flatMap { (kmsKeyId, kmsRegion, localKey) =>
      of(kmsKeyId, kmsRegion, localKey).fold(
        reason => ConfigValue.failed(ConfigError(reason)),
        ConfigValue.default(_)
      )
    }

  private[auth] def of(
      kmsKeyId: Option[String],
      kmsRegion: Option[String],
      localKey: Option[String]
  ): Either[String, SessionCipherConfig] =
    (kmsKeyId, kmsRegion, localKey) match {
      case (Some(_), _, Some(_)) =>
        Left(
          "HORIZON_SESSION_CIPHER_KMS_KEY_ID and HORIZON_SESSION_CIPHER_KEY are both set: " +
            "the session cipher has one master key"
        )
      case (Some(keyId), region, None) => Right(AwsKms(keyId, region))
      case (None, Some(_), _)          =>
        Left("HORIZON_SESSION_CIPHER_KMS_REGION is set without HORIZON_SESSION_CIPHER_KMS_KEY_ID")
      case (None, None, Some(encoded)) =>
        ByteVector
          .fromBase64(encoded)
          .toRight("HORIZON_SESSION_CIPHER_KEY is not valid base64")
          .flatMap(DataKey.fromBytes(_).leftMap(reason => s"HORIZON_SESSION_CIPHER_KEY: $reason"))
          .map(LocalKey(_))
      case (None, None, None) =>
        Left(
          "the session cipher needs a master key: HORIZON_SESSION_CIPHER_KMS_KEY_ID (AWS KMS) " +
            "or HORIZON_SESSION_CIPHER_KEY (a local key)"
        )
    }
}
