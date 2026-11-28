package horizon.scip

import java.security.MessageDigest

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
  def toBytes: Array[Byte] = {
    val out = new Array[Byte](16)
    var k   = 0
    while k < 8 do {
      out(k) = ((hi >>> ((7 - k) * 8)) & 0xff).toByte
      out(k + 8) = ((lo >>> ((7 - k) * 8)) & 0xff).toByte
      k += 1
    }
    out
  }

  def toHex: String = f"$hi%016x$lo%016x"

  override def toString: String = toHex
}

object Digest128 {

  /** Reads back what [[Digest128.toBytes]] wrote — a `bytea` out of Postgres.
    *
    * Returns the width it found rather than throwing, because the caller is decoding a
    * database row: a stored digest of the wrong width means the row was written by
    * something that disagreed with the schema's `octet_length` check, and that is worth a
    * message naming the width.
    */
  def fromBytes(bytes: Array[Byte]): Either[String, Digest128] =
    if bytes.length == 16 then Right(Digest128(longAt(bytes, 0), longAt(bytes, 8)))
    else Left(s"a 128-bit digest is 16 bytes, got ${bytes.length}")

  /** SHA-256 truncated to its leading 128 bits.
    *
    * SHA-256 rather than a faster non-cryptographic hash because these digests are
    * primary keys in a shared database: they must be reproducible byte-for-byte across
    * JVM versions and machines, and they must not be cheap to collide on purpose, since
    * a chosen collision would be a way to redirect another repository's navigation.
    */
  def sha256(bytes: Array[Byte]): Digest128 = {
    val d = MessageDigest.getInstance("SHA-256").digest(bytes)
    Digest128(longAt(d, 0), longAt(d, 8))
  }

  private def longAt(bytes: Array[Byte], offset: Int): Long = {
    var acc = 0L
    var k   = 0
    while k < 8 do {
      acc = (acc << 8) | (bytes(offset + k) & 0xffL)
      k += 1
    }
    acc
  }
}
