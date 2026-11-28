package horizon.auth

import java.security.MessageDigest

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import scodec.bits.ByteVector

/** Argon2id for the one secret in this module that is both long-lived and has no issuer
  * to revoke it early: the fallback upload token (spec §5 — "stored as Argon2 hashes").
  * Everything else here is either a fast one-way hash over high-entropy CSPRNG output
  * ([[SessionToken]]) or recoverable by design ([[TokenCipher]]); this is the one secret
  * where a slow, memory-hard hash earns its cost.
  *
  * Parameters are OWASP's current Argon2id baseline (m=19 MiB, t=2, p=1) — more than
  * enough for a check that runs once per upload request, nothing like a login endpoint
  * taking thousands of guesses a second.
  */
object Argon2Hasher {

  val SaltBytes: Int = 16
  val HashBytes: Int = 32

  private val MemoryKib   = 19 * 1024
  private val Iterations  = 2
  private val Parallelism = 1

  final case class Hash(salt: ByteVector, output: ByteVector)

  def hash(secret: ByteVector, salt: ByteVector): Hash = {
    require(salt.size == SaltBytes, s"Argon2 salt is $SaltBytes bytes, got ${salt.size}")
    Hash(salt, derive(secret, salt))
  }

  /** Constant-time by construction: [[MessageDigest.isEqual]] is specified to take time
    * independent of where the first mismatching byte falls, which matters here even
    * though the *verification* already took milliseconds — a timing side channel in the
    * final comparison would still leak the hash byte by byte.
    */
  def verify(secret: ByteVector, expected: Hash): Boolean =
    MessageDigest.isEqual(derive(secret, expected.salt).toArray, expected.output.toArray)

  private def derive(secret: ByteVector, salt: ByteVector): ByteVector = {
    val generator = Argon2BytesGenerator()
    val params    = Argon2Parameters
      .Builder(Argon2Parameters.ARGON2_id)
      .withVersion(Argon2Parameters.ARGON2_VERSION_13)
      .withIterations(Iterations)
      .withMemoryAsKB(MemoryKib)
      .withParallelism(Parallelism)
      .withSalt(salt.toArray)
      .build()
    generator.init(params)
    val output = new Array[Byte](HashBytes)
    val _      = generator.generateBytes(secret.toArray, output)
    ByteVector.view(output)
  }
}
