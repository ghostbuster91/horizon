package horizon.viewer

import io.circe.Decoder

/** Horizon's 0-based, end-exclusive range, in UTF-16 code units: what a JavaScript string
  * is indexed in, so a range cuts a line's text as it is.
  */
final case class Range(startLine: Int, startCharacter: Int, endLine: Int, endCharacter: Int)
    derives Decoder

/** A location and where it opens: `hostUrl` on its code host, when that has a page for it,
  * `horizonUrl` here, always (ADR 0047).
  */
final case class Location(
    repoOwner: String,
    repoName: String,
    path: String,
    commitSha: String,
    range: Range,
    hostUrl: Option[String],
    horizonUrl: String
) derives Decoder {
  def repository: String = s"$repoOwner/$repoName"
  def describe: String   = s"$path:${range.startLine + 1}"
}

final case class Hover(
    displayName: Option[String],
    signature: Option[String],
    documentation: List[String]
) derives Decoder

final case class Occurrence(range: Range) derives Decoder

/** The file as Horizon has it. `tracked` is whether git tracks it at the commit (ADR 0046),
  * `hostUrl` its page on the code host.
  */
final case class File(
    commitSha: String,
    ref: Option[String],
    language: Option[String],
    text: String,
    tracked: Option[Boolean],
    hostUrl: Option[String],
    occurrences: List[Occurrence]
)

/** What [[Viewer]] knows of a token: what it is and where it is defined. */
final case class SymbolInfo(hover: Option[Hover], definitions: List[Location])

final case class ReferencesPage(
    totalCount: Int,
    nodes: List[Location],
    endCursor: Option[String]
)

/** A token on one line, `[start, end)` in its characters. */
final case class Token(line: Int, start: Int, end: Int) {
  def length: Int = end - start
}
