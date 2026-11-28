package horizon.ingest

import cats.effect.IO

/** A file as the git mirror has it at the indexed commit. */
final case class GitBlob(sha: String, lineCount: Int)

/** Read access to one commit of a repository's bare mirror (spec §3: JGit).
  *
  * Required rather than optional, because SCIP indexes carry no source text by default
  * (notes §4) — file contents can only come from here. Ingest uses it for two things: to
  * record `document.git_blob_sha`, and to notice that the index describes a file the
  * mirror does not have.
  *
  * A missing path is **not** a failure. It usually means the index was built from a dirty
  * tree, and the navigation data is still mostly good, so spec §4 makes it a snapshot
  * warning. An absent *commit* is a different matter and fails the job before any of this
  * is reached.
  */
trait GitSnapshot {
  def blob(path: String): IO[Option[GitBlob]]
}
