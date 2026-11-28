package horizon.occurrence

/** Why a stored occurrence blob could not be read.
  *
  * Returned rather than thrown, and the reason is different from the one in
  * `horizon.scip.index`. A blob is read while serving a request for one file, so a corrupt
  * one should cost that file its precise ranges — the tier-1 postings in Postgres are
  * still there, and the API can still say which files reference a symbol (spec §3). An
  * exception here would turn a storage fault into a failed query for a whole document.
  */
enum OccurrenceBlobError {

  /** The bytes do not begin with the blob magic — almost certainly the wrong object. */
  case NotABlob

  /** A blob written by a newer format than this binary knows.
    *
    * Worth its own case: the blob format is **persisted data**, so a format change is a
    * migration, and a reader that is simply behind should say so rather than report
    * corruption.
    */
  case UnsupportedVersion(version: Int)

  case UnsupportedCodec(codec: Int)

  /** The framing did not decode: truncated, or not what it claims to be. */
  case Malformed(detail: String)

  def message: String = this match {
    case NotABlob              => "not a Horizon occurrence blob (bad magic)"
    case UnsupportedVersion(v) =>
      s"occurrence blob is format version $v; this build understands ${OccurrenceBlob.FormatVersion}"
    case UnsupportedCodec(codec) => s"occurrence blob uses unknown compression codec $codec"
    case Malformed(detail)       => s"malformed occurrence blob: $detail"
  }
}
