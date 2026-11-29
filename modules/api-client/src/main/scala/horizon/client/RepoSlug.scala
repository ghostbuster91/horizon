package horizon.client

/** A repository as Horizon names it: GHE's `owner/name`. */
final case class RepoSlug(owner: String, name: String) {
  def render: String = s"$owner/$name"

  /** Owners and names compare case-insensitively, as GHE and `repository(owner, name)` do. */
  def sameAs(other: RepoSlug): Boolean =
    owner.equalsIgnoreCase(other.owner) && name.equalsIgnoreCase(other.name)
}

/** Where a workspace's `origin` points, reduced to the `owner/name` Horizon indexes it under.
  * Accepts the remote URL forms git does: `https://host/owner/name(.git)`,
  * `ssh://git@host[:port]/owner/name(.git)` and scp-like `git@host:owner/name(.git)`.
  */
object RemoteUrl {

  private val ScpLike    = "^[^/@]+@[^/:]+:(.+)$".r
  private val WithScheme = "^[a-zA-Z][a-zA-Z0-9+.-]*://[^/]+/(.+)$".r

  def slug(url: String): Option[RepoSlug] = {
    val path = url.trim match {
      case WithScheme(rest) => Some(rest)
      case ScpLike(rest)    => Some(rest)
      case _                => None
    }
    path.flatMap { p =>
      p.stripSuffix("/")
        .stripSuffix(".git")
        .split('/')
        .toList
        .filter(_.nonEmpty)
        .takeRight(2) match {
        case owner :: name :: Nil => Some(RepoSlug(owner, name))
        case _                    => None
      }
    }
  }
}
