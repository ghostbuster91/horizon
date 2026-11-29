package horizon.lsp

import java.net.{URLDecoder, URLEncoder}
import java.nio.charset.StandardCharsets.UTF_8

/** A repository as Horizon names it: GHE's `owner/name`. */
final case class RepoSlug(owner: String, name: String) {
  def render: String = s"$owner/$name"

  /** Owners and names compare case-insensitively, as GHE and `repository(owner, name)` do. */
  def sameAs(other: RepoSlug): Boolean =
    owner.equalsIgnoreCase(other.owner) && name.equalsIgnoreCase(other.name)
}

/** A file in another repository at an exact commit, as the editor sees it (ADR 0010):
  * `horizon://<owner>/<name>@<commitSha>/<path>`. Each path segment is percent-encoded, so
  * a path survives the round trip through an editor's URI handling unchanged.
  */
final case class HorizonUri(repo: RepoSlug, commitSha: String, path: String) {
  def render: String =
    s"${HorizonUri.Scheme}://${enc(repo.owner)}/${enc(repo.name)}@$commitSha/" +
      path.split('/').map(enc).mkString("/")

  private def enc(segment: String): String =
    URLEncoder.encode(segment, UTF_8).replace("+", "%20")
}

object HorizonUri {

  val Scheme: String = "horizon"

  private val Shape = "^horizon://([^/]+)/([^/@]+)@([0-9a-fA-F]{7,64})/(.+)$".r

  def parse(raw: String): Option[HorizonUri] =
    raw match {
      case Shape(owner, name, sha, path) =>
        val segments = path.split('/').toList.map(dec)
        Option.when(segments.forall(s => s.nonEmpty && s != "." && s != ".."))(
          HorizonUri(RepoSlug(dec(owner), dec(name)), sha.toLowerCase, segments.mkString("/"))
        )
      case _ => None
    }

  private def dec(segment: String): String = URLDecoder.decode(segment.replace("+", "%2B"), UTF_8)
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
