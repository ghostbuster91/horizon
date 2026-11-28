package horizon.scip

import java.security.MessageDigest

import scodec.bits.ByteVector

/** A 128-bit digest, carried as two longs rather than a byte array so that equality,
  * hashing and ordering come for free and nothing ever needs a defensive copy.
  *
  * 128 bits is the width Horizon persists for [[SymbolKeys.SymbolHash]] and
  * [[SymbolKeys.SymbolKey]]. A collision there is not a missing link, it is navigation
  * into the wrong definition, so the width is chosen for the birthday bound rather
  * than for the table size: ~2^64 distinct symbols before a coin-flip collision, against
  * an estimate in the low billions for the whole estate.
  */
final case class Digest128(hi: Long, lo: Long) {

  /** Big-endian, 16 bytes — the form that goes into a Postgres `bytea`. */
  def bytes: ByteVector = ByteVector.fromLong(hi) ++ ByteVector.fromLong(lo)

  /** For the JDBC and protobuf boundaries, which both want an array. */
  def toBytes: Array[Byte] = bytes.toArray

  def toHex: String = f"$hi%016x$lo%016x"

  override def toString: String = toHex
}

object Digest128 {

  /** The persisted width, in bytes. */
  val Width: Int = 16

  /** Reads back what [[Digest128.bytes]] wrote — a `bytea` out of Postgres.
    *
    * Returns the width it found rather than throwing, because the caller is decoding a
    * database row: a stored digest of the wrong width means the row was written by
    * something that disagreed with the schema's `octet_length` check, and that is worth a
    * message naming the width.
    */
  def fromBytes(bytes: ByteVector): Either[String, Digest128] =
    if bytes.size == Width then Right(Digest128(bytes.take(8).toLong(), bytes.drop(8).toLong()))
    else Left(s"a 128-bit digest is $Width bytes, got ${bytes.size}")

  def fromBytes(bytes: Array[Byte]): Either[String, Digest128] =
    fromBytes(ByteVector.view(bytes))

  /** One `MessageDigest` per thread rather than one per call. `getInstance` looks up and
    * instantiates a provider every time, which is real cost on ingest's hot path — hashing
    * every symbol and occurrence in a large snapshot — and a plain field would not be
    * thread-safe, since a `MessageDigest` carries mutable running state. Safe to reuse
    * across calls on the same thread: `digest(bytes)` is the one-shot form that updates,
    * finalizes and resets the instance in one call, so no state survives between hashes.
    */
  private val digesters: ThreadLocal[MessageDigest] =
    ThreadLocal.withInitial(() => MessageDigest.getInstance("SHA-256"))

  /** SHA-256 truncated to its leading 128 bits.
    *
    * SHA-256 rather than a faster non-cryptographic hash because these digests are
    * primary keys in a shared database: they must be reproducible byte-for-byte across
    * JVM versions and machines, and they must not be cheap to collide on purpose, since
    * a chosen collision would be a way to redirect another repository's navigation.
    */
  def sha256(bytes: ByteVector): Digest128 = {
    val digest = ByteVector.view(digesters.get().digest(bytes.toArray))
    Digest128(digest.take(8).toLong(), digest.slice(8, 16).toLong())
  }
}
