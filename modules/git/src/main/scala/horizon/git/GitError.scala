package horizon.git

/** Why the mirror could not answer.
  *
  * All three are job-level failures, which is the point of separating them from "that path
  * is not in this commit" — the latter is an `Option` and a snapshot warning, these abort
  * the job (spec §4).
  */
enum GitError {

  /** The index names a commit the mirror does not have, even after fetching.
    *
    * Spec §4 asserts the commit exists before writing anything: an index for a commit
    * whose source we cannot read is useless, and serving a snapshot with no contents is
    * worse than failing the upload.
    */
  case CommitNotFound(repo: String, commitSha: String)

  /** Cloning or fetching failed — network, credentials, or a repository that is gone. */
  case MirrorUnavailable(repo: String, detail: String)

  /** The path exists but is not a file: a directory, a submodule, a symlink. */
  case NotABlob(repo: String, path: String)

  /** `org` or `name` is not safe to use as a path component — empty, `.`/`..`, or
    * containing a path separator — and so cannot be turned into a mirror directory
    * without risking escaping `root`.
    */
  case InvalidRepoSlug(slug: String)

  def message: String = this match {
    case CommitNotFound(repo, sha)       => s"$repo has no commit $sha, even after fetching"
    case MirrorUnavailable(repo, detail) => s"could not mirror $repo: $detail"
    case NotABlob(repo, path)            => s"$repo: $path is not a file"
    case InvalidRepoSlug(slug)           => s"$slug is not a valid mirror path"
  }
}

/** Carries a [[GitError]] through `IO`. The errors stay an enum because callers match on
  * them to decide between failing a job and recording a warning.
  */
final case class GitException(error: GitError)
    extends RuntimeException(error.message, null, false, false)
