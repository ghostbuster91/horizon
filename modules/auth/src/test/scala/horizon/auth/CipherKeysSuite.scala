package horizon.auth

import scala.concurrent.duration.*

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import scodec.bits.ByteVector
import skunk.Session
import weaver.SimpleIOSuite

import horizon.db.Sessions

/** ADR 0024's keyring against the real `session_cipher_key` table: the first key, rotation
  * and retirement as a running process sees them, and what a master that is not the
  * configured one leaves behind. The master here is a local key, which is a real
  * [[KeyWrapping]] and not a double: it is how Horizon runs without a KMS.
  */
object CipherKeysSuite extends SimpleIOSuite {

  private val plaintext = ByteVector.encodeUtf8("gho_exampleAccessToken1234567890").toOption.get
  private val context   = SealContext.session(ByteVector.fill(32)(1), UserId(1L))

  private def wrapping(seed: Byte = 1): KeyWrapping[IO] = {
    val key = DataKey.fromBytes(ByteVector.fill(DataKey.Bytes.toLong)(seed)).toOption.get
    KeyWrapping.local(key, SessionCipherConfig.LocalKey(key).master)
  }

  private def pool(harness: AuthHarness): Resource[IO, Session[IO]] =
    Sessions.single(harness.database.config)

  private val unexpected: Throwable => IO[Unit] =
    failure => IO.raiseError(IllegalStateException("a load failed", failure))

  /** Stale at once and never cooling down: every [[CipherKeys.current]] is a load. */
  private def alwaysLoading(harness: AuthHarness, master: KeyWrapping[IO]): IO[CipherKeys[IO]] =
    CipherKeys.stored(
      pool(harness),
      master,
      unexpected,
      ttl = Duration.Zero,
      cooldown = Duration.Zero
    )

  private def stored(harness: AuthHarness): IO[List[StoredCipherKey]] =
    harness.withSession(SessionCipherKeys.sql(_).all)

  test("the first process makes the first key, and the next process opens what it sealed") {
    val harness = AuthHarness.create("cipher_keys_first")
    for {
      first     <- CipherKeys.stored(pool(harness), wrapping(), unexpected)
      second    <- CipherKeys.stored(pool(harness), wrapping(), unexpected)
      rows      <- stored(harness)
      sealedBox <- TokenCipher.instance(first).encrypt(plaintext, context)
      opened    <- TokenCipher.instance(second).decrypt(sealedBox, context)
      primary   <- second.current.map(_.primary)
    } yield expect.all(
      rows.map(_.master) == List(wrapping().master),
      rows.map(_.id) == List(primary),
      opened == Right(plaintext)
    )
  }

  test("what is stored is the key wrapped, never the key") {
    val harness = AuthHarness.create("cipher_keys_wrapped")
    for {
      keys    <- CipherKeys.stored(pool(harness), wrapping(), unexpected)
      keyring <- keys.current
      rows    <- stored(harness)
    } yield expect(rows.forall(row => !row.wrapped.containsSlice(keyring.primaryKey.bytes)))
  }

  test("a rotated key seals from the next load on, and older boxes still open") {
    val harness = AuthHarness.create("cipher_keys_rotated")
    for {
      keys    <- alwaysLoading(harness, wrapping())
      cipher   = TokenCipher.instance(keys)
      before  <- keys.current.map(_.primary)
      old     <- cipher.encrypt(plaintext, context)
      rotated <- CipherKeys.rotate(pool(harness), wrapping()).map(_._1)
      after   <- keys.current
      fresh   <- cipher.encrypt(plaintext, context)
      opened  <- cipher.decrypt(old, context)
    } yield expect.all(
      rotated.value > before.value,
      after.primary == rotated,
      after.ids == Set(before, rotated),
      fresh.slice(1, 5) == ByteVector.fromInt(rotated.value),
      opened == Right(plaintext)
    )
  }

  test("a process that has not reloaded yet opens a box sealed under a key it has not seen") {
    val harness = AuthHarness.create("cipher_keys_behind")
    for {
      // Loaded once, then stale only an hour from now: this process learns of the new key
      // from the box alone.
      behind    <- CipherKeys.stored(pool(harness), wrapping(), unexpected, ttl = 1.hour)
      before    <- behind.current.map(_.primary)
      rotated   <- CipherKeys.rotate(pool(harness), wrapping()).map(_._1)
      ahead     <- CipherKeys.stored(pool(harness), wrapping(), unexpected)
      sealedBox <- TokenCipher.instance(ahead).encrypt(plaintext, context)
      unaware   <- behind.current.map(_.primary)
      opened    <- TokenCipher.instance(behind).decrypt(sealedBox, context)
      adopted   <- behind.current.map(_.primary)
    } yield expect.all(
      unaware == before,
      opened == Right(plaintext),
      adopted == rotated
    )
  }

  test("boxes naming unknown keys cost one load per cooldown, however many arrive") {
    val harness = AuthHarness.create("cipher_keys_cooldown")
    for {
      loads   <- Ref.of[IO, Int](0)
      counted  = Resource.eval(loads.update(_ + 1)) *> pool(harness)
      keys    <- CipherKeys.stored(counted, wrapping(), unexpected, ttl = 1.hour, cooldown = 1.hour)
      atStart <- loads.get
      // Twenty requests at once, each with a box whose key this process does not have.
      _        <- List.fill(20)(keys.refreshed).parSequence
      afterAll <- loads.get
      _        <- keys.refreshed
      later    <- loads.get
    } yield expect.all(afterAll == atStart + 1, later == afterAll)
  }

  test("a retired key is gone at the next load, and its boxes no longer open") {
    val harness = AuthHarness.create("cipher_keys_retired")
    val master  = wrapping().master
    for {
      keys      <- alwaysLoading(harness, wrapping())
      cipher     = TokenCipher.instance(keys)
      first     <- keys.current.map(_.primary)
      sealedBox <- cipher.encrypt(plaintext, context)
      second    <- CipherKeys.rotate(pool(harness), wrapping()).map(_._1)
      primary   <- harness.withSession(SessionCipherKeys.sql(_).retire(second, master))
      missing   <- harness.withSession(SessionCipherKeys.sql(_).retire(CipherKeyId(9999), master))
      retired   <- harness.withSession(SessionCipherKeys.sql(_).retire(first, master))
      after     <- keys.current
      opened    <- cipher.decrypt(sealedBox, context)
    } yield expect.all(
      primary == Left(RetireRefused.Primary),
      missing == Left(RetireRefused.NoSuchKey),
      retired == Right(()),
      after.ids == Set(second),
      opened == Left(TokenCipher.DecryptError.UnknownKey(first))
    )
  }

  test("another master's keys are ignored, and a new master starts a keyring of its own") {
    val harness = AuthHarness.create("cipher_keys_other_master")
    for {
      old       <- CipherKeys.stored(pool(harness), wrapping(seed = 1), unexpected)
      oldKey    <- old.current.map(_.primary)
      sealedBox <- TokenCipher.instance(old).encrypt(plaintext, context)
      // The same deployment, restarted with a different master key.
      changed <- CipherKeys.stored(pool(harness), wrapping(seed = 2), unexpected)
      keyring <- changed.current
      opened  <- TokenCipher.instance(changed).decrypt(sealedBox, context)
      rows    <- stored(harness)
      // No longer anyone's primary, so it can be cleaned up under the new master.
      cleaned <-
        harness.withSession(SessionCipherKeys.sql(_).retire(oldKey, wrapping(seed = 2).master))
    } yield expect.all(
      wrapping(seed = 1).master != wrapping(seed = 2).master,
      !keyring.ids.contains(oldKey),
      keyring.ids.size == 1,
      opened == Left(TokenCipher.DecryptError.UnknownKey(oldKey)),
      rows.map(_.master).toSet == Set(wrapping(seed = 1).master, wrapping(seed = 2).master),
      cleaned == Right(())
    )
  }

  test("a key its own master cannot unwrap fails the start, naming the key") {
    val harness = AuthHarness.create("cipher_keys_unwrappable")
    val master  = wrapping().master
    for {
      id <- harness.withSession(
              SessionCipherKeys.sql(_).insert(master, ByteVector.fill(60)(7))
            )
      started <- CipherKeys.stored(pool(harness), wrapping(), unexpected).attempt
    } yield expect.all(
      started.isLeft,
      started.left.exists(_.getMessage.contains(s"session cipher key ${id.value}"))
    )
  }

  test("a failed reload keeps the keys in hand, reports it, and recovers when the cause is gone") {
    val harness = AuthHarness.create("cipher_keys_failed_reload")
    val master  = wrapping().master
    for {
      failures <- Ref.of[IO, Int](0)
      keys     <- CipherKeys.stored(
                pool(harness),
                wrapping(),
                _ => failures.update(_ + 1),
                ttl = Duration.Zero,
                cooldown = Duration.Zero
              )
      cipher     = TokenCipher.instance(keys)
      sealedBox <- cipher.encrypt(plaintext, context)
      good      <- keys.current.map(_.primary)
      bad       <- harness.withSession(SessionCipherKeys.sql(_).insert(master, ByteVector.fill(60)(7)))
      during    <- keys.current
      opened    <- cipher.decrypt(sealedBox, context)
      reported  <- failures.get
      // The bad key is the newest of its master, so it goes the way an operator would
      // remove it: by hand.
      _     <- harness.withSession(_.execute(deleteKey)(bad))
      after <- keys.current
      quiet <- failures.get
    } yield expect.all(
      during.primary == good,
      opened == Right(plaintext),
      reported >= 1,
      after.ids == Set(good),
      quiet == reported
    )
  }

  private val deleteKey: skunk.Command[CipherKeyId] = {
    import skunk.implicits.*
    sql"DELETE FROM session_cipher_key WHERE id = ${AuthCodecs.cipherKeyId}".command
  }
}
