package horizon.browser

import scala.scalajs.js.URIUtils.decodeURIComponent
import scala.util.Try

import io.circe.parser.parse
import io.circe.{Json, JsonObject}

/** A file as GHE shows it: which repository, at exactly which commit, which path. */
final case class PageFile(owner: String, repo: String, commit: String, path: String)

/** Reads [[PageFile]] off GHE's code view (ADR 0035). Nothing here touches the DOM: the
  * content script hands in the page's address and what the code view embedded, so this
  * is what the tests run against.
  *
  * The address alone is not enough: `/{owner}/{repo}/blob/{ref}/{path}` may name a branch
  * whose slashes cannot be told from the path's, and a branch moves. The code view embeds
  * the commit it rendered (`refInfo.currentOid`) and the file's path in a JSON payload,
  * whose nesting differs between GHE versions, so it is searched for rather than walked.
  */
object GitHubPage {

  private val Sha = "^[0-9a-f]{40}$".r

  /** `owner`, `repo` and everything after `blob/`, for a file page's address. */
  def blobAddress(pathname: String): Option[(String, String, String)] =
    pathname.split('/').toList.drop(1) match {
      case owner :: repo :: "blob" :: rest if rest.nonEmpty && owner.nonEmpty && repo.nonEmpty =>
        Try((decode(owner), decode(repo), rest.map(decode).mkString("/"))).toOption
      case _ => None
    }

  /** The file a page at `pathname` shows, from the code view's embedded payload — provided
    * the payload describes this address (`initialPath`, GHE's `react-app` attribute) and
    * not the one the tab first loaded, which GHE's in-page navigation leaves behind.
    */
  def file(pathname: String, initialPath: String, payload: String): Option[PageFile] =
    blobAddress(pathname).filter(_ => samePath(pathname, initialPath)).flatMap {
      case (owner, repo, refAndPath) =>
        parse(payload).toOption
          .flatMap(commitAndPath)
          .collect {
            case (commit, path) if refAndPath == path || refAndPath.endsWith(s"/$path") =>
              PageFile(owner, repo, commit, path)
          }
    }

  private def samePath(a: String, b: String): Boolean =
    Try(decode(a) == decode(b)).getOrElse(false)

  private def decode(segment: String): String = decodeURIComponent(segment)

  /** The first object, depth first, holding both `refInfo.currentOid` (a full commit sha)
    * and `path`: one route's view of the page, in any GHE version's payload.
    */
  def commitAndPath(json: Json): Option[(String, String)] =
    json.fold(
      jsonNull = None,
      jsonBoolean = _ => None,
      jsonNumber = _ => None,
      jsonString = _ => None,
      jsonArray = _.iterator.map(commitAndPath).collectFirst { case Some(found) => found },
      jsonObject = obj =>
        here(obj).orElse(obj.values.iterator.map(commitAndPath).collectFirst { case Some(found) =>
          found
        })
    )

  private def here(obj: JsonObject): Option[(String, String)] =
    for {
      refInfo <- obj("refInfo").flatMap(_.asObject)
      commit  <- refInfo("currentOid").flatMap(_.asString).filter(Sha.matches)
      path    <- obj("path").flatMap(_.asString).filter(_.nonEmpty)
    } yield (commit, path)
}
