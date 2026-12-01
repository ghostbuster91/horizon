package horizon.lsp

import java.net.{URLDecoder, URLEncoder}
import java.nio.charset.StandardCharsets.UTF_8

import horizon.client.RepoSlug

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
        for {
          decodedOwner <- dec(owner).filter(isSafeSegment)
          decodedName  <- dec(name).filter(isSafeSegment)
          segments     <- decodeSegments(path)
        } yield HorizonUri(
          RepoSlug(decodedOwner, decodedName),
          sha.toLowerCase,
          segments.mkString("/")
        )
      case _ => None
    }

  private def decodeSegments(path: String): Option[List[String]] = {
    val raw = path.split("/", -1).toList
    raw.foldRight(Option(List.empty[String])) { (seg, acc) =>
      for {
        tail    <- acc
        decoded <- dec(seg).filter(isSafeSegment)
      } yield decoded :: tail
    }
  }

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
