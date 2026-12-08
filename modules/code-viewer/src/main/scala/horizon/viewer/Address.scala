package horizon.viewer

import scala.scalajs.js.URIUtils.decodeURIComponent
import scala.util.Try

/** The file a viewer page shows, read off its address, as `Links.horizonUrl` writes it:
  * `/view/<owner>/<name>/<commit>/<path>`, each segment percent-encoded on its own.
  */
final case class Address(owner: String, name: String, commit: String, path: String) {
  def repository: String = s"$owner/$name"
}

object Address {

  /** `None` for anything that names no file: too few segments, or one that does not decode. */
  def parse(pathname: String): Option[Address] =
    pathname.split('/').toList.filter(_.nonEmpty) match {
      case "view" :: segments if segments.size >= 4 =>
        segments
          .foldRight(Option(List.empty[String]))((segment, rest) =>
            rest.flatMap(tail => decoded(segment).map(_ :: tail))
          )
          .collect { case owner :: name :: commit :: path =>
            Address(owner, name, commit, path.mkString("/"))
          }
      case _ => None
    }

  /** The 0-based line a `#L<n>` fragment names. */
  def line(hash: String): Option[Int] =
    hash.stripPrefix("#").stripPrefix("L").toIntOption.filter(_ > 0).map(_ - 1)

  private def decoded(segment: String): Option[String] =
    Try(decodeURIComponent(segment)).toOption
}
