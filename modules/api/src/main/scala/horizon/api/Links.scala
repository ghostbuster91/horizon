package horizon.api

import org.http4s.Uri

import horizon.ingest.MavenArtifact

/** A web host with a page for each file of a repository at a commit (ADR 0047). One case
  * per page layout, not per deployment: GHE and github.com lay theirs out alike.
  */
enum CodeHost {

  /** `web` is the host's root, `https://ghe.example.com` or `https://github.com`. */
  case GitHub(web: Uri)

  /** The page of `path` in `owner/name` at `commitSha`, at `line` (0-based) when given. */
  def fileUrl(
      owner: String,
      name: String,
      commitSha: String,
      path: String,
      line: Option[Int]
  ): Uri =
    this match {
      case GitHub(web) =>
        val file = Links.segments(path).foldLeft(web / owner / name / "blob" / commitSha)(_ / _)
        line.fold(file)(line => file.withFragment(s"L${line + 1}"))
    }
}

/** Where a location can be opened on the web (ADR 0047): on its repository's code host,
  * when that host has a page for it, and always in Horizon's own viewer (`/view`).
  *
  * Which host a repository is on is decided here, from what a `repo` row already says:
  * every repository is GHE's, the one Horizon signs in with, except a Maven artifact
  * (ADR 0037), which is on no host. A repository from another host would make this a
  * per-row fact; nothing ingests one yet.
  *
  * A file git does not track at the commit (ADR 0046) has no page on any host. One whose
  * tracking is not known, every snapshot from before that ADR, is taken to be tracked, as
  * every link was before it.
  */
final case class Links(ghe: Option[CodeHost], horizon: Uri) {

  def hostOf(org: String): Option[CodeHost] =
    if MavenArtifact.isMavenOrg(org) then None else ghe

  def hostUrl(
      org: String,
      name: String,
      commitSha: String,
      path: String,
      tracked: Option[Boolean],
      line: Option[Int]
  ): Option[String] =
    if tracked.contains(false) then None
    else hostOf(org).map(_.fileUrl(org, name, commitSha, path, line).renderString)

  /** The viewer's page for the file, served by `http.ViewerRoutes`. */
  def horizonUrl(
      org: String,
      name: String,
      commitSha: String,
      path: String,
      line: Option[Int]
  ): String = {
    val file =
      Links.segments(path).foldLeft(horizon / "view" / org / name / commitSha)(_ / _)
    line.fold(file)(line => file.withFragment(s"L${line + 1}")).renderString
  }

  def location(
      org: String,
      name: String,
      path: String,
      range: Range,
      commitSha: String,
      ref: Option[String],
      tracked: Option[Boolean]
  ): Location =
    Location(
      repoOwner = org,
      repoName = name,
      path = path,
      range = range,
      commitSha = commitSha,
      ref = ref,
      hostUrl = hostUrl(org, name, commitSha, path, tracked, Some(range.startLine)),
      horizonUrl = horizonUrl(org, name, commitSha, path, Some(range.startLine))
    )
}

object Links {

  /** GHE as the host, from the OAuth host Horizon signs in with, and Horizon's own origin
    * from where GHE sends a login back to (`HORIZON_GHE_OAUTH_REDIRECT_URI`): the address people
    * reach Horizon by.
    */
  def of(gheHost: Uri, redirectUri: Uri): Links =
    Links(
      Some(CodeHost.GitHub(gheHost.withPath(Uri.Path.empty))),
      redirectUri.withPath(Uri.Path.empty).copy(query = org.http4s.Query.empty, fragment = None)
    )

  /** No code host, and Horizon on localhost: what a test that does not care gets. */
  val local: Links = Links(None, Uri.unsafeFromString("http://localhost:8080"))

  /** A repo-relative path's segments, each encoded on its own by the `/` that adds it. */
  private[api] def segments(path: String): List[String] =
    path.split('/').toList.filter(_.nonEmpty)
}
