package horizon.auth

import cats.effect.{IO, Ref}
import scodec.bits.*
import weaver.SimpleIOSuite

/** AES-256-GCM round-tripping the one secret spec §5 keeps recoverable, the retained GHE
  * access token, in ADR 0024's sealed box: it names its key and opens only for the context
  * it was sealed with.
  */
object TokenCipherSuite extends SimpleIOSuite {

  private def key(seed: Byte): ByteVector = ByteVector.fill(DataKey.Bytes.toLong)(seed)

  private def cipher(seed: Byte = 0): TokenCipher =
    TokenCipher.instance(CipherKeys.fixed(key(seed)))

  private val plaintext = ByteVector.encodeUtf8("gho_exampleAccessToken1234567890").toOption.get

  private def session(hashSeed: Byte, user: Long): SealContext =
    SealContext.session(ByteVector.fill(32)(hashSeed), UserId(user))

  private val context = session(1, 10L)

  /** A keyring whose keys change when it is asked to look again: what a process sees when
    * another one rotated.
    */
  private def rotating(before: Keyring, after: Keyring): IO[(CipherKeys[IO], IO[Int])] =
    Ref.of[IO, Int](0).map { refreshes =>
      val keys = new CipherKeys[IO] {
        def current: IO[Keyring]   = refreshes.get.map(n => if n == 0 then before else after)
        def refreshed: IO[Keyring] = refreshes.update(_ + 1).as(after)
      }
      (keys, refreshes.get)
    }

  private def dataKey(seed: Byte): DataKey = DataKey.fromBytes(key(seed)).toOption.get

  test("decrypt recovers exactly what encrypt sealed") {
    val c = cipher()
    for {
      sealedBox <- c.encrypt(plaintext, context)
      opened    <- c.decrypt(sealedBox, context)
    } yield expect.same(Right(plaintext), opened)
  }

  test("two encryptions of the same plaintext produce different ciphertext") {
    // The random nonce is the whole reason: reusing one would leak equality between two
    // sessions' tokens to anyone who can read the table.
    val c = cipher()
    for {
      a <- c.encrypt(plaintext, context)
      b <- c.encrypt(plaintext, context)
    } yield expect(a != b)
  }

  test("a sealed box is the version, the key id, a nonce, then ciphertext and tag") {
    cipher().encrypt(plaintext, context).map { sealedBox =>
      expect.all(
        sealedBox.take(5) == hex"0100000000",
        sealedBox.size == 5L + 12L + plaintext.size + 16L
      )
    }
  }

  test("a flipped byte in the ciphertext fails to decrypt rather than returning garbage") {
    val c = cipher()
    for {
      sealedBox <- c.encrypt(plaintext, context)
      tampered   = sealedBox.update(sealedBox.size - 1, (sealedBox.last ^ 0x01).toByte)
      opened    <- c.decrypt(tampered, context)
    } yield expect.same(Left(TokenCipher.DecryptError.BadTag), opened)
  }

  test("a box sealed for one session row does not open for another row or another user") {
    val c = cipher()
    for {
      sealedBox <- c.encrypt(plaintext, context)
      otherRow  <- c.decrypt(sealedBox, session(2, 10L))
      otherUser <- c.decrypt(sealedBox, session(1, 11L))
    } yield expect.all(
      otherRow == Left(TokenCipher.DecryptError.BadTag),
      otherUser == Left(TokenCipher.DecryptError.BadTag)
    )
  }

  test("a sealed token is not a device handle, nor a device handle a sealed token") {
    val c = cipher()
    for {
      token    <- c.encrypt(plaintext, context)
      handle   <- c.encrypt(plaintext, SealContext.deviceHandle)
      asHandle <- c.decrypt(token, SealContext.deviceHandle)
      asToken  <- c.decrypt(handle, context)
    } yield expect.all(
      asHandle == Left(TokenCipher.DecryptError.BadTag),
      asToken == Left(TokenCipher.DecryptError.BadTag)
    )
  }

  test("bytes that are not a sealed box are malformed: too short, or another version") {
    val c = cipher()
    for {
      sealedBox  <- c.encrypt(plaintext, context)
      short      <- c.decrypt(ByteVector.fill(4)(0), context)
      empty      <- c.decrypt(ByteVector.empty, context)
      newVersion <- c.decrypt(sealedBox.update(0, 2.toByte), context)
    } yield expect.all(
      short == Left(TokenCipher.DecryptError.Malformed),
      empty == Left(TokenCipher.DecryptError.Malformed),
      newVersion == Left(TokenCipher.DecryptError.Malformed)
    )
  }

  test("decrypting with a different key fails rather than silently succeeding") {
    for {
      sealedBox <- cipher(1).encrypt(plaintext, context)
      opened    <- cipher(2).decrypt(sealedBox, context)
    } yield expect.same(Left(TokenCipher.DecryptError.BadTag), opened)
  }

  test("the newest key seals, and a box sealed under an older key still opens") {
    val older = Keyring.single(CipherKeyId(1), dataKey(1))
    val both  = Keyring.of(Map(CipherKeyId(1) -> dataKey(1), CipherKeyId(2) -> dataKey(2))).get
    for {
      old    <- TokenCipher.instance(fixedRing(older)).encrypt(plaintext, context)
      rotated = TokenCipher.instance(fixedRing(both))
      fresh  <- rotated.encrypt(plaintext, context)
      opened <- rotated.decrypt(old, context)
    } yield expect.all(
      old.slice(1, 5) == hex"00000001",
      fresh.slice(1, 5) == hex"00000002",
      opened == Right(plaintext)
    )
  }

  test("a box naming a key the keyring lacks is opened after looking for keys once more") {
    val older = Keyring.single(CipherKeyId(1), dataKey(1))
    val both  = Keyring.of(Map(CipherKeyId(1) -> dataKey(1), CipherKeyId(2) -> dataKey(2))).get
    for {
      // Sealed by a process that already has key 2; opened by one that has not seen it.
      sealedBox          <- TokenCipher.instance(fixedRing(both)).encrypt(plaintext, context)
      (keys, refreshes)  <- rotating(before = older, after = both)
      behind              = TokenCipher.instance(keys)
      known              <- TokenCipher.instance(fixedRing(older)).encrypt(plaintext, context)
      openedKnown        <- behind.decrypt(known, context)
      refreshesForKnown  <- refreshes
      opened             <- behind.decrypt(sealedBox, context)
      refreshesForUnseen <- refreshes
    } yield expect.all(
      openedKnown == Right(plaintext),
      refreshesForKnown == 0,
      opened == Right(plaintext),
      refreshesForUnseen == 1
    )
  }

  test("a box naming a key that exists nowhere is refused as an unknown key") {
    val ring = Keyring.single(CipherKeyId(1), dataKey(1))
    for {
      sealedBox <- TokenCipher.instance(fixedRing(ring)).encrypt(plaintext, context)
      // Key id 1 rewritten to 7: no such key, and the id is authenticated besides.
      renamed = sealedBox.patch(1, hex"00000007")
      opened <- TokenCipher.instance(fixedRing(ring)).decrypt(renamed, context)
    } yield expect.same(Left(TokenCipher.DecryptError.UnknownKey(CipherKeyId(7))), opened)
  }

  test("a box whose key id is rewritten to another real key does not open under it") {
    val both = Keyring.of(Map(CipherKeyId(1) -> dataKey(1), CipherKeyId(2) -> dataKey(1))).get
    val one  = Keyring.single(CipherKeyId(1), dataKey(1))
    for {
      sealedBox <- TokenCipher.instance(fixedRing(one)).encrypt(plaintext, context)
      // Both ids hold the same key bytes here, so only the authenticated header refuses it.
      renamed = sealedBox.patch(1, hex"00000002")
      opened <- TokenCipher.instance(fixedRing(both)).decrypt(renamed, context)
    } yield expect.same(Left(TokenCipher.DecryptError.BadTag), opened)
  }

  pureTest("the key must be exactly 32 bytes") {
    expect(
      try {
        val _ = CipherKeys.fixed(ByteVector.fill(16)(0))
        false
      } catch case _: IllegalArgumentException => true
    )
  }

  pureTest("a data key does not print its bytes") {
    expect.same("DataKey(<redacted>)", dataKey(9).toString)
  }

  private def fixedRing(keyring: Keyring): CipherKeys[IO] =
    new CipherKeys[IO] {
      def current: IO[Keyring]   = IO.pure(keyring)
      def refreshed: IO[Keyring] = IO.pure(keyring)
    }
}
