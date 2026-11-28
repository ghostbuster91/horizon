package horizon.auth

import scodec.bits.ByteVector
import weaver.SimpleIOSuite

/** AES-256-GCM round-tripping the one secret spec §5 keeps recoverable: the retained GHE
  * access token.
  */
object TokenCipherSuite extends SimpleIOSuite {

  private def cipher(seed: Byte = 0): TokenCipher =
    TokenCipher.instance(ByteVector.fill(TokenCipher.KeyBytes.toLong)(seed))

  private val plaintext = ByteVector.encodeUtf8("gho_exampleAccessToken1234567890").toOption.get

  test("decrypt recovers exactly what encrypt sealed") {
    val c = cipher()
    c.encrypt(plaintext).map(sealedBox => expect.same(Right(plaintext), c.decrypt(sealedBox)))
  }

  test("two encryptions of the same plaintext produce different ciphertext") {
    // The random nonce is the whole reason: reusing one would leak equality between two
    // sessions' tokens to anyone who can read the table.
    val c = cipher()
    for {
      a <- c.encrypt(plaintext)
      b <- c.encrypt(plaintext)
    } yield expect(a != b)
  }

  test("a flipped byte in the ciphertext fails to decrypt rather than returning garbage") {
    val c = cipher()
    c.encrypt(plaintext).map { sealedBox =>
      val tampered = sealedBox.update(sealedBox.size - 1, (sealedBox.last ^ 0x01).toByte)
      expect.same(Left(TokenCipher.DecryptError.BadTag), c.decrypt(tampered))
    }
  }

  pureTest("a sealed box too short to contain a nonce is reported as truncated") {
    val c = cipher()
    expect.same(Left(TokenCipher.DecryptError.Truncated), c.decrypt(ByteVector.fill(4)(0)))
  }

  test("decrypting with a different key fails rather than silently succeeding") {
    cipher(1).encrypt(plaintext).map { sealedBox =>
      expect.same(Left(TokenCipher.DecryptError.BadTag), cipher(2).decrypt(sealedBox))
    }
  }

  pureTest("the key must be exactly 32 bytes") {
    expect(
      try {
        val _ = TokenCipher.instance(ByteVector.fill(16)(0))
        false
      } catch case _: IllegalArgumentException => true
    )
  }
}
