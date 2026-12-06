package horizon.lsp

import java.net.{URLDecoder, URLEncoder}
import java.nio.charset.StandardCharsets.UTF_8

import cats.syntax.all.*

import horizon.client.RepoSlug

/** A file in another repository at an exact commit, as the editor sees it (ADR 0010):
  * `horizon://<owner>/<name>@<commitSha>/<path>`. Each path segment is percent-encoded, so
  * a path survives the round trip through an editor's URI handling unchanged.
  */
final case class HorizonUri(repo: RepoSlug, commitSha: String, path: String) {
  def render: String = HorizonUri.root(repo, commitSha) + HorizonUri.encodePath(path)
}

/** A directory of a repository at an exact commit: a [[HorizonUri]] ending in a slash,
  * `horizon://<owner>/<name>@<commitSha>/<path>/`, and with no path at all for the
  * repository's root. A file's URI never ends in one, so the slash alone tells them apart.
  * It is what `horizon/listFiles` takes, and what it names a subdirectory with.
  */
final case class HorizonDirectory(repo: RepoSlug, commitSha: String, path: Option[String]) {
  def render: String =
    HorizonUri.root(repo, commitSha) +
      path.filter(_.nonEmpty).fold("")(p => HorizonUri.encodePath(p) + "/")
}

object HorizonDirectory {

  private val Shape = "^horizon://([^/]+)/([^/@]+)@([0-9a-fA-F]{7,64})/(?:(.+)/)?$".r

  def parse(raw: String): Option[HorizonDirectory] =
    raw match {
      case Shape(owner, name, sha, path) =>
        for {
          decodedOwner <- HorizonUri.segment(owner)
          decodedName  <- HorizonUri.segment(name)
          // The root has no path group at all, which the pattern hands over as null.
          segments <- Option(path).traverse(HorizonUri.decodeSegments)
        } yield HorizonDirectory(
          RepoSlug(decodedOwner, decodedName),
          sha.toLowerCase,
          segments.map(_.mkString("/"))
        )
      case _ => None
    }
}

object HorizonUri {

  val Scheme: String = "horizon"

  private val Shape = "^horizon://([^/]+)/([^/@]+)@([0-9a-fA-F]{7,64})/(.+)$".r

  def parse(raw: String): Option[HorizonUri] =
    raw match {
      case Shape(owner, name, sha, path) =>
        for {
          decodedOwner <- segment(owner)
          decodedName  <- segment(name)
          segments     <- decodeSegments(path)
        } yield HorizonUri(
          RepoSlug(decodedOwner, decodedName),
          sha.toLowerCase,
          segments.mkString("/")
        )
      case _ => None
    }

  private[lsp] def root(repo: RepoSlug, commitSha: String): String =
    s"$Scheme://${enc(repo.owner)}/${enc(repo.name)}@$commitSha/"

  private[lsp] def encodePath(path: String): String =
    path.split('/').map(enc).mkString("/")

  private def enc(segment: String): String =
    URLEncoder.encode(segment, UTF_8).replace("+", "%20")

  /** One decoded segment of a URI, or nothing if it is not safe to use as one. */
  private[lsp] def segment(raw: String): Option[String] = dec(raw).filter(isSafeSegment)

  private[lsp] def decodeSegments(path: String): Option[List[String]] =
    path.split("/", -1).toList.traverse(segment)

  /** Rejects empty segments, dot-segments, NUL bytes, and encoded path separators (`%2F`,
    * `%5C`) that could smuggle traversal across `split('/')`.
    */
  private def isSafeSegment(segment: String): Boolean =
    segment.nonEmpty &&
      segment != "." &&
      segment != ".." &&
      !segment.exists(c => c == '/' || c == '\\' || c == '\u0000')

  private def dec(segment: String): Option[String] =
    try Some(URLDecoder.decode(segment.replace("+", "%2B"), UTF_8))
    catch case _: IllegalArgumentException => None
}
