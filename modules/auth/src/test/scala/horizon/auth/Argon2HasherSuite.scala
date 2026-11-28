package horizon.auth

import scodec.bits.ByteVector
import weaver.SimpleIOSuite

object Argon2HasherSuite extends SimpleIOSuite {

  private val salt   = ByteVector.fill(Argon2Hasher.SaltBytes.toLong)(7)
  private val secret = ByteVector.encodeUtf8("a very secret upload token").toOption.get

  pureTest("the right secret verifies against its own hash") {
    expect(Argon2Hasher.verify(secret, Argon2Hasher.hash(secret, salt)))
  }

  pureTest("the wrong secret does not verify") {
    val wrong = ByteVector.encodeUtf8("a different secret entirely").toOption.get
    expect(!Argon2Hasher.verify(wrong, Argon2Hasher.hash(secret, salt)))
  }

  pureTest("the same secret with a different salt hashes to a different output") {
    val otherSalt = ByteVector.fill(Argon2Hasher.SaltBytes.toLong)(9)
    expect(Argon2Hasher.hash(secret, salt).output != Argon2Hasher.hash(secret, otherSalt).output)
  }

  pureTest("a salt of the wrong width is rejected") {
    expect(
      try {
        val _ = Argon2Hasher.hash(secret, ByteVector.fill(4)(0))
        false
      } catch case _: IllegalArgumentException => true
    )
  }
}
