package horizon.auth

import java.util.Base64

import scodec.bits.ByteVector
import weaver.SimpleIOSuite

/** `HORIZON_SESSION_CIPHER_*`: one master key, and nothing set that would be ignored. */
object SessionCipherConfigSuite extends SimpleIOSuite {

  private def encoded(seed: Byte, bytes: Int = DataKey.Bytes): String =
    Base64.getEncoder.encodeToString(Array.fill(bytes)(seed))

  pureTest("a KMS key id is AWS KMS, with or without a region") {
    val plain  = SessionCipherConfig.of(Some("alias/horizon"), None, None)
    val region = SessionCipherConfig.of(Some("alias/horizon"), Some("eu-central-1"), None)
    expect.all(
      plain == Right(SessionCipherConfig.AwsKms("alias/horizon", None)),
      region == Right(SessionCipherConfig.AwsKms("alias/horizon", Some("eu-central-1"))),
      plain.map(_.master) == Right("aws-kms:alias/horizon")
    )
  }

  pureTest("a local key is 32 bytes of base64") {
    val local = SessionCipherConfig.of(None, None, Some(encoded(1)))
    expect.all(
      local.exists {
        case SessionCipherConfig.LocalKey(key) => key.bytes == ByteVector.fill(32)(1)
        case _                                 => false
      },
      SessionCipherConfig.of(None, None, Some(encoded(1, bytes = 16))).isLeft,
      SessionCipherConfig.of(None, None, Some("not base64!")).isLeft
    )
  }

  pureTest("both masters, no master, and a region without KMS are refused") {
    expect.all(
      SessionCipherConfig.of(Some("alias/horizon"), None, Some(encoded(1))).isLeft,
      SessionCipherConfig.of(None, None, None).isLeft,
      SessionCipherConfig.of(None, Some("eu-central-1"), Some(encoded(1))).isLeft,
      SessionCipherConfig.of(None, Some("eu-central-1"), None).isLeft
    )
  }

  pureTest("a local master is named by a fingerprint: stable, and different per key") {
    val names = List[Byte](1, 1, 2).map(seed =>
      SessionCipherConfig.of(None, None, Some(encoded(seed))).map(_.master)
    )
    expect.all(
      names.forall(_.exists(_.matches("local:[0-9a-f]{16}"))),
      names(0) == names(1),
      names(0) != names(2),
      // Not a hash of the key that anything else computes.
      !names(0).exists(_.endsWith(Sha256.of(ByteVector.fill(32)(1)).take(8).toHex))
    )
  }
}
