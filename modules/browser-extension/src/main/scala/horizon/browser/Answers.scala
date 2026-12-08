package horizon.browser

import io.circe.{ACursor, Decoder, Json}

/** Horizon's 0-based, end-exclusive range, characters in UTF-16 code units (scip-notes §6):
  * the units a JavaScript string is indexed in, so a range indexes a line's text as it is.
  */
final case class Range(startLine: Int, startCharacter: Int, endLine: Int, endCharacter: Int)
    derives Decoder

/** One token on one line: `[start, end)` in that line's characters. */
final case class Span(line: Int, start: Int, end: Int) {
  def length: Int = end - start
}

/** A file's tokens by line, which is how the page asks: "what is on the line under the
  * pointer". A range spanning lines is no token a pointer rests on and is left out; two
  * occurrences of one range (a definition and a reference to it, say) are one token.
  */
final case class OccurrenceIndex(byLine: Map[Int, Vector[Span]]) {
  def onLine(line: Int): Vector[Span] = byLine.getOrElse(line, Vector.empty)
  def size: Int                       = byLine.valuesIterator.map(_.size).sum
}

object OccurrenceIndex {

  def of(ranges: List[Range]): OccurrenceIndex =
    OccurrenceIndex(
      ranges
        .collect {
          case r if r.startLine == r.endLine && r.endCharacter > r.startCharacter =>
            Span(r.startLine, r.startCharacter, r.endCharacter)
        }
        .distinct
        .groupBy(_.line)
        .view
        .mapValues(_.sortBy(span => (span.start, span.end)).toVector)
        .toMap
    )

  /** Of the spans a point falls in, the narrowest: where occurrences nest, the innermost
    * is the token under the pointer.
    */
  def narrowest(spans: Iterable[Span]): Option[Span] =
    spans.minByOption(_.length)
}

/** A location and where it opens (ADR 0047): `hostUrl` is its line on its code host, when
  * that has a page for it, `horizonUrl` its line in Horizon's viewer, always.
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

  /** Where a page of `origin` sends it: GHE's page when it is on this GHE, the page this
    * extension decorates, so navigation carries on from there; Horizon's viewer otherwise,
    * where it carries on too. Never a code host's page that does not exist: a generated
    * source (ADR 0046) or a Maven artifact's file has none.
    */
  def url(origin: String): String =
    hostUrl.filter(url => Origin.ofPage(url).exists(_ == origin)).getOrElse(horizonUrl)
}

final case class Hover(
    displayName: Option[String],
    signature: Option[String],
    documentation: List[String]
) derives Decoder

final case class PageInfo(hasNextPage: Boolean, endCursor: Option[String]) derives Decoder

final case class References(totalCount: Int, nodes: List[Location], pageInfo: PageInfo)
    derives Decoder

/** What the file the page shows is, to Horizon. */
enum Indexing {
  case Indexed(index: OccurrenceIndex)

  /** Neither the repository nor the commit is known to Horizon, for this viewer. */
  case CommitNotIndexed

  /** The commit is, but not this file: not a language the index covers. */
  case FileNotIndexed
}

object Answers {

  /** `data` followed down `fields`, stopping at the first `null`: the API's "no such
    * repository/snapshot/document".
    */
  def at(data: Json, fields: String*): Option[ACursor] =
    fields.foldLeft(Option[ACursor](data.hcursor)) { (cursor, field) =>
      cursor.map(_.downField(field)).filter(_.focus.exists(!_.isNull))
    }

  private final case class Occurrence(range: Range) derives Decoder

  def indexing(data: Json): Either[String, Indexing] =
    at(data, "repository", "snapshot") match {
      case None           => Right(Indexing.CommitNotIndexed)
      case Some(snapshot) =>
        at(snapshot.focus.getOrElse(Json.Null), "document") match {
          case None           => Right(Indexing.FileNotIndexed)
          case Some(document) =>
            document
              .get[List[Occurrence]]("occurrences")
              .left
              .map(_.getMessage)
              .map(occurrences => Indexing.Indexed(OccurrenceIndex.of(occurrences.map(_.range))))
        }
    }

  private def inDocument[A: Decoder](data: Json, field: String): Either[String, Option[A]] =
    at(data, "repository", "snapshot", "document", field) match {
      case None         => Right(None)
      case Some(cursor) => cursor.as[A].left.map(_.getMessage).map(Some(_))
    }

  def definitions(data: Json): Either[String, List[Location]] =
    inDocument[List[Location]](data, "definition").map(_.getOrElse(Nil))

  def hover(data: Json): Either[String, Option[Hover]] =
    inDocument[Hover](data, "hover")

  def references(data: Json): Either[String, Option[References]] =
    inDocument[References](data, "references")

  def viewer(data: Json): Option[String] =
    at(data, "viewer", "login").flatMap(_.as[String].toOption)
}
