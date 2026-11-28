package horizon.ingest

import cats.effect.IO
import scodec.bits.ByteVector

/** Where occurrence blobs and raw uploads live (spec §3: MinIO or S3).
  *
  * An interface here because the ingest write path is testable without a bucket, and
  * because the choice between MinIO and S3 is a deployment one. The read side will want
  * this too — the API fetches a blob when a file is opened — so when a second consumer
  * appears this moves to a module they can share.
  */
trait ObjectStore {

  /** Stores `bytes` under `key` and returns the URI to record in
    * `document.occurrence_blob_uri`.
    *
    * Overwrites: ingest is idempotent on `(repo, commit_sha, tool_name)` (spec §4), so a
    * re-upload writes the same keys again, and with a deterministic blob format those are
    * the same bytes.
    */
  def put(key: String, bytes: ByteVector): IO[String]

  def get(uri: String): IO[ByteVector]
}
