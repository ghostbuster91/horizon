package horizon.git

import scodec.bits.ByteVector

/** What the mirror knows about one file at one commit.
  *
  * `sha` is git's own blob id, which is what `document.git_blob_sha` stores (spec §3). It
  * is worth keeping even though nothing reads it yet: it is the only way to notice later
  * that an index was built from a tree that does not match the commit it claims (spec §4).
  */
final case class GitBlob(sha: String, lineCount: Int)

/** Read access to one commit of a repository's bare mirror.
  *
  * Required rather than optional, because SCIP indexes carry no source text by default
  * (notes §4) — file contents can only come from here. Ingest uses it to record blob shas
  * and to notice that the index describes a file the mirror does not have; the API will use
  * it for `Document.text` (spec §6).
  *
  * A missing path is **not** a failure. It usually means the index was built from a dirty
  * tree, and the navigation data is still mostly good, so spec §4 makes it a snapshot
  * warning. An absent *commit* is a different matter and fails before any of this is
  * reachable — see [[GitMirrors.open]].
  */
trait GitSnapshot[F[_]] {

  def blob(path: String): F[Option[GitBlob]]

  /** The file's bytes, or nothing if the commit does not have that path.
    *
    * Bytes rather than a `String`: `text_document_encoding` is always UTF-8 from our
    * indexer (notes §15), but a repository can contain a file that is not valid UTF-8 at
    * all, and the decision of what to do about that belongs to whoever is rendering it.
    */
  def contents(path: String): F[Option[ByteVector]]
}
