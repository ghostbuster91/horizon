package horizon.auth

import scala.concurrent.duration.*

import cats.effect.std.Mutex
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import scodec.bits.ByteVector
import skunk.Session

/** The data keys a [[TokenCipher]] works with: the newest seals, any of them opens. */
final case class Keyring private (
    primary: CipherKeyId,
    primaryKey: DataKey,
    private val all: Map[CipherKeyId, DataKey]
) {
  def key(id: CipherKeyId): Option[DataKey] = all.get(id)

  def ids: Set[CipherKeyId] = all.keySet
}

object Keyring {

  /** `None` when there is no key at all, which is not a keyring. */
  def of(keys: Map[CipherKeyId, DataKey]): Option[Keyring] =
    keys.maxByOption((id, _) => id.value).map((id, key) => Keyring(id, key, keys))

  def single(id: CipherKeyId, key: DataKey): Keyring = Keyring(id, key, Map(id -> key))
}

/** Where a [[TokenCipher]] gets its keys (ADR 0024). */
trait CipherKeys[F[_]] {

  /** The keyring as last loaded, loaded again once it is older than the source's TTL. */
  def current: F[Keyring]

  /** For a box naming a key [[current]] does not have: the keyring loaded again now,
    * unless that was done moments ago.
    */
  def refreshed: F[Keyring]
}

object CipherKeys {

  /** How long a process goes without looking for new or retired keys. A rotation or a
    * retirement reaches every api process within this, with no restart.
    */
  val DefaultTtl: FiniteDuration = 5.minutes

  /** The least time between two loads that a box naming an unknown key asked for, and
    * between two tries of a load that failed. A client can send such boxes as fast as it
    * likes, and they must not become a query each.
    */
  val DefaultCooldown: FiniteDuration = 30.seconds

  /** One key that never changes, for tests and tools that have no database to keep keys
    * in. `key` must be [[DataKey.Bytes]] long: checked with `require`, as a value fixed in
    * the code that calls this, so a wrong width throws before anything runs.
    */
  def fixed(key: ByteVector): CipherKeys[IO] =
    DataKey.fromBytes(key) match {
      case Left(reason)   => throw IllegalArgumentException(reason)
      case Right(dataKey) =>
        val keyring = Keyring.single(CipherKeyId(0), dataKey)
        new CipherKeys[IO] {
          def current: IO[Keyring]   = IO.pure(keyring)
          def refreshed: IO[Keyring] = IO.pure(keyring)
        }
    }

  /** The keys in `session_cipher_key` that `wrapping`'s master wrapped, unwrapped once and
    * kept in memory. The first key is made here when the master has none yet, so a new
    * deployment, or one pointed at a new master, needs no step of its own.
    *
    * Loading fails the start of the process when it fails: a key that cannot be unwrapped
    * is a misconfigured master, and every session would fail to authenticate. Once
    * running, a failed load keeps the keyring it has, tells `onFailure`, and is tried
    * again after `cooldown`.
    */
  def stored(
      sessions: Resource[IO, Session[IO]],
      wrapping: KeyWrapping[IO],
      onFailure: Throwable => IO[Unit],
      ttl: FiniteDuration = DefaultTtl,
      cooldown: FiniteDuration = DefaultCooldown
  ): IO[CipherKeys[IO]] =
    for {
      mutex   <- Mutex[IO]
      keyring <- load(sessions, wrapping, _ => None)
      now     <- IO.monotonic
      state   <- Ref.of[IO, Loaded](Loaded(keyring, staleAt = now + ttl, lookAgainAt = now))
    } yield new CipherKeys[IO] {

      def current: IO[Keyring] =
        unless(_.staleAt) { (loaded, now, succeeded) =>
          loaded.copy(staleAt = now + (if succeeded then ttl else cooldown))
        }

      /** A load of its own, not one [[current]] happened to make: a rotation right after
        * that one must still be found the first time a box names the new key.
        */
      def refreshed: IO[Keyring] =
        unless(_.lookAgainAt) { (loaded, now, succeeded) =>
          loaded.copy(
            staleAt = if succeeded then now + ttl else loaded.staleAt,
            lookAgainAt = now + cooldown
          )
        }

      /** The keyring in hand while the clock is before `goodUntil`, and after that a load,
        * whose outcome `stamp` records as the times of the next ones.
        */
      private def unless(
          goodUntil: Loaded => FiniteDuration
      )(stamp: (Loaded, FiniteDuration, Boolean) => Loaded): IO[Keyring] =
        (IO.monotonic, state.get).flatMapN { (now, loaded) =>
          if now < goodUntil(loaded) then IO.pure(loaded.keyring)
          else mutex.lock.surround(reload(goodUntil, stamp))
        }

      /** One load at a time: whoever waited for the lock looks again first, and finds what
        * the one who held it loaded.
        */
      private def reload(
          goodUntil: Loaded => FiniteDuration,
          stamp: (Loaded, FiniteDuration, Boolean) => Loaded
      ): IO[Keyring] =
        (IO.monotonic, state.get).flatMapN { (now, loaded) =>
          if now < goodUntil(loaded) then IO.pure(loaded.keyring)
          else
            load(sessions, wrapping, loaded.keyring.key).attempt.flatMap { outcome =>
              val next = stamp(
                outcome.fold(_ => loaded, fresh => loaded.copy(keyring = fresh)),
                now,
                outcome.isRight
              )
              outcome.swap.toOption.traverse_(onFailure(_).attempt) *>
                state.set(next).as(next.keyring)
            }
        }
    }

  /** A new data key under `wrapping`'s master, which becomes the primary of every process
    * that loads after this: `horizon session-key rotate`, and the first key of a master.
    *
    * The master is asked before a database session is taken, so no session is held across
    * a call to KMS.
    */
  def rotate(
      sessions: Resource[IO, Session[IO]],
      wrapping: KeyWrapping[IO]
  ): IO[(CipherKeyId, DataKey)] =
    wrapping.generate.flatMap { generated =>
      sessions
        .use(SessionCipherKeys.sql(_).insert(wrapping.master, generated.wrapped))
        .map(_ -> generated.key)
    }

  /** `known` is the keyring in hand: a key it already holds is not unwrapped again, so a
    * load asks the master only about keys it has not seen.
    *
    * Two processes starting together on an empty table each make a key. Both keys stay
    * usable, the newer one becomes everyone's primary at the next load, and a box sealed
    * under the other is opened through [[CipherKeys.refreshed]].
    */
  private def load(
      sessions: Resource[IO, Session[IO]],
      wrapping: KeyWrapping[IO],
      known: CipherKeyId => Option[DataKey]
  ): IO[Keyring] =
    sessions
      .use(SessionCipherKeys.sql(_).wrappedBy(wrapping.master))
      .flatMap(
        _.traverse(stored =>
          known(stored.id)
            .fold(unwrap(wrapping, stored))(IO.pure)
            .map(stored.id -> _)
        )
      )
      .map(keys => Keyring.of(keys.toMap))
      .flatMap {
        case Some(keyring) => IO.pure(keyring)
        case None          => rotate(sessions, wrapping).map((id, key) => Keyring.single(id, key))
      }

  private def unwrap(wrapping: KeyWrapping[IO], stored: StoredCipherKey): IO[DataKey] =
    wrapping
      .unwrap(stored.wrapped)
      .adaptError(failure =>
        IllegalStateException(
          s"session cipher key ${stored.id.value} cannot be unwrapped by ${wrapping.master}",
          failure
        )
      )

  /** `staleAt` is when [[CipherKeys.current]] loads again, `lookAgainAt` the earliest
    * [[CipherKeys.refreshed]] may: both on the monotonic clock.
    */
  private final case class Loaded(
      keyring: Keyring,
      staleAt: FiniteDuration,
      lookAgainAt: FiniteDuration
  )
}
