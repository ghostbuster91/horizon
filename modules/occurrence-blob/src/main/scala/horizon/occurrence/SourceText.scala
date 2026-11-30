package horizon.occurrence

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

import com.github.luben.zstd.Zstd
import scodec.bits.ByteVector

/** One document's source text as persisted in object storage (ADR 0014).
  *
  * A plain zstd frame of the UTF-8 text, nothing around it. Unlike [[OccurrenceBlob]] this
  * needs no magic or version byte of its own: the payload is text, which has no format to
  * evolve, and a zstd frame already starts with zstd's magic number and records its
  * decompressed size, which is all a reader needs to check before allocating.
  */
object SourceText {

  /** The same ceiling [[OccurrenceBlob]] puts on what a stored object may claim to expand
    * to, for the same reason: this is read on a request, and a corrupt frame header must
    * not become an `OutOfMemoryError`.
    */
  val MaxUncompressedBytes: Int = OccurrenceBlob.MaxUncompressedBytes

  def encode(text: String): ByteVector =
    ByteVector.view(Zstd.compress(text.getBytes(UTF_8)))

  def decode(stored: ByteVector): Either[SourceTextError, String] = {
    val frame = stored.toArray
    val size  = Zstd.getFrameContentSize(frame)
    if (size < 0) Left(SourceTextError.Malformed(s"not a zstd frame with a known size ($size)"))
    else if (size > MaxUncompressedBytes) Left(SourceTextError.TooLarge(size))
    else
      // zstd-jni signals corruption by exception; this is where that boundary is crossed.
      try {
        val bytes = Zstd.decompress(frame, size.toInt)
        if (bytes.length != size)
          Left(SourceTextError.Malformed(s"decoded ${bytes.length} bytes, frame says $size"))
        else Right(String(bytes, UTF_8))
      } catch {
        case failure: Exception => Left(SourceTextError.Malformed(s"zstd: ${failure.getMessage}"))
      }
  }

  /** What `document` records about a file, computed from its text. */
  def factsOf(text: String): SourceFacts = {
    val bytes = text.getBytes(UTF_8)
    SourceFacts(gitBlobSha(bytes), lineCount(bytes))
  }

  /** The id git gives these bytes as a blob: SHA-1 over `blob <size>\0` and the bytes.
    *
    * So `document.git_blob_sha` keeps meaning what it did when it was read from a git
    * mirror (ADR 0003), and matches `git hash-object` on the file in the checkout whenever the file was valid
    * UTF-8 to begin with.
    */
  private def gitBlobSha(bytes: Array[Byte]): String = {
    val digest = MessageDigest.getInstance("SHA-1")
    digest.update(s"blob ${bytes.length}\u0000".getBytes(UTF_8))
    ByteVector.view(digest.digest(bytes)).toHex
  }

  /** Lines as an editor counts them, as the git mirror of ADR 0003 counted them: a trailing
    * newline does not start another line, and an empty file has none.
    */
  private def lineCount(bytes: Array[Byte]): Int = {
    val newlines = bytes.count(_ == '\n')
    if (bytes.isEmpty) 0
    else if (bytes.last == '\n') newlines
    else newlines + 1
  }
}

/** `document.git_blob_sha` and `document.line_count` for one file. */
final case class SourceFacts(gitBlobSha: String, lineCount: Int)

/** Why stored source text could not be read. Returned rather than thrown, as with
  * [[OccurrenceBlobError]]: a corrupt object should cost one file its text, not fail a
  * whole query.
  */
enum SourceTextError {
  case Malformed(detail: String)
  case TooLarge(claimed: Long)

  def message: String = this match {
    case Malformed(detail) => s"malformed source text: $detail"
    case TooLarge(claimed) =>
      s"source text claims $claimed bytes, over the ${SourceText.MaxUncompressedBytes} limit"
  }
}
