package horizon.auth

import java.time.Instant

import cats.effect.IO
import scodec.bits.ByteVector
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.db.Codecs

/** One row of `session_cipher_key`: a data key as stored, which is to say wrapped. */
final case class StoredCipherKey(
    id: CipherKeyId,
    master: String,
    wrapped: ByteVector,
    createdAt: Instant
)

/** Why [[SessionCipherKeys.retire]] deleted nothing. */
enum RetireRefused {
  case NoSuchKey

  /** The newest key of the configured master, which every api process seals with. Deleting
    * it would leave them sealing sessions under a key no restarted process could load.
    */
  case Primary
}

/** `session_cipher_key`: the session cipher's data keys, wrapped (ADR 0024). Nothing here
  * unwraps one. [[CipherKeys]] does that, with the master.
  */
final class SessionCipherKeys private (session: Session[IO]) {

  /** Every key, newest first, whatever wrapped it: what `horizon session-key list` shows. */
  def all: IO[List[StoredCipherKey]] =
    session.execute(SessionCipherKeysStatements.all)

  /** The keys one master wrapped, which are the ones a process configured with that
    * master can use.
    */
  def wrappedBy(master: String): IO[List[StoredCipherKey]] =
    session.execute(SessionCipherKeysStatements.wrappedBy)(master)

  def insert(master: String, wrapped: ByteVector): IO[CipherKeyId] =
    session.unique(SessionCipherKeysStatements.insert)((master, wrapped))

  /** Deletes a key, and with it every session sealed under it: they stop authenticating
    * once each api process has reloaded its keyring ([[CipherKeys.DefaultTtl]]). The
    * primary of `master`, the configured one, is refused: rotate first.
    */
  def retire(id: CipherKeyId, master: String): IO[Either[RetireRefused, Unit]] =
    session.option(SessionCipherKeysStatements.retire)((id, master, master)).flatMap {
      case Some(_) => IO.pure(Right(()))
      case None    =>
        session
          .option(SessionCipherKeysStatements.exists)(id)
          .map(found => Left(found.fold(RetireRefused.NoSuchKey)(_ => RetireRefused.Primary)))
    }
}

object SessionCipherKeys {
  def sql(session: Session[IO]): SessionCipherKeys = new SessionCipherKeys(session)
}

private object SessionCipherKeysStatements {

  private val stored: Decoder[StoredCipherKey] =
    (AuthCodecs.cipherKeyId *: text *: AuthCodecs.byteVectorBytea *: Codecs.instant)
      .to[StoredCipherKey]

  val all: Query[Void, StoredCipherKey] =
    sql"""SELECT id, master, wrapped_key, created_at FROM session_cipher_key
           ORDER BY id DESC""".query(stored)

  val wrappedBy: Query[String, StoredCipherKey] =
    sql"""SELECT id, master, wrapped_key, created_at FROM session_cipher_key
           WHERE master = $text
           ORDER BY id DESC""".query(stored)

  val insert: Query[(String, ByteVector), CipherKeyId] =
    sql"""INSERT INTO session_cipher_key (master, wrapped_key)
          VALUES ($text, ${AuthCodecs.byteVectorBytea})
          RETURNING id""".query(AuthCodecs.cipherKeyId)

  val retire: Query[(CipherKeyId, String, String), CipherKeyId] =
    sql"""DELETE FROM session_cipher_key k
           WHERE k.id = ${AuthCodecs.cipherKeyId}
             AND NOT (k.master = $text
                      AND k.id = (SELECT max(id) FROM session_cipher_key WHERE master = $text))
          RETURNING k.id""".query(AuthCodecs.cipherKeyId)

  val exists: Query[CipherKeyId, Int] =
    sql"SELECT 1 FROM session_cipher_key WHERE id = ${AuthCodecs.cipherKeyId}".query(int4)
}
