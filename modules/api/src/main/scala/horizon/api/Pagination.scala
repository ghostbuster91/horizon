package horizon.api

import java.util.Base64

/** Relay cursor pagination (spec §6's operational rule: "Mandatory Relay cursor pagination
  * on every list. No unbounded `references`.").
  *
  * Every paginated list in this schema is ordered by a `bigint` surrogate id, so a cursor
  * is just that id, opaquely encoded — opaque because Relay's contract is that a cursor is
  * a token the client echoes back, never a value it parses or constructs itself.
  *
  * Forward pagination only (`first`/`after`): nothing in spec §6 asks for `last`/`before`,
  * and every list here is naturally produced in ascending-id order by the query that feeds
  * it. `hasPreviousPage` is therefore approximated as "an `after` cursor was given" rather
  * than a real backward count — true for every access pattern this schema has, since the
  * only way to be past the first page is to have paged forward into it.
  */
object Pagination {

  /** The hard ceiling applied when a caller omits `first` or asks for an unreasonable
    * amount — "no unbounded list" has to hold even when the client simply forgets to ask.
    */
  val DefaultPageSize: Int = 50
  val MaxPageSize: Int     = 200

  def pageSize(first: Option[Int]): Int =
    first.getOrElse(DefaultPageSize).max(1).min(MaxPageSize)

  def encodeCursor(id: Long): String =
    Base64.getUrlEncoder.withoutPadding.encodeToString(s"horizon:$id".getBytes("UTF-8"))

  def decodeCursor(cursor: String): Option[Long] =
    try {
      val decoded = String(Base64.getUrlDecoder.decode(cursor), "UTF-8")
      if decoded.startsWith("horizon:") then decoded.drop("horizon:".length).toLongOption
      else None
    } catch case _: IllegalArgumentException => None

  /** Builds a `Connection`'s `pageInfo` from a page that was fetched one row oversized
    * (`limit = pageSize + 1`) — the standard trick for getting `hasNextPage` without a
    * separate `COUNT(*)`. `rows` must already be trimmed to `pageSize` by the caller;
    * this only computes the cursors and the two booleans.
    */
  def pageInfo[A](rows: List[A], hasMore: Boolean, after: Option[String])(
      idOf: A => Long
  ): PageInfo =
    PageInfo(
      hasNextPage = hasMore,
      hasPreviousPage = after.isDefined,
      startCursor = rows.headOption.map(a => encodeCursor(idOf(a))),
      endCursor = rows.lastOption.map(a => encodeCursor(idOf(a)))
    )

  /** Splits a `limit + 1`-sized fetch into the page to return and whether there was more. */
  def splitOverfetch[A](rows: List[A], limit: Int): (List[A], Boolean) =
    if rows.size > limit then (rows.take(limit), true) else (rows, false)
}

final case class PageInfo(
    hasNextPage: Boolean,
    hasPreviousPage: Boolean,
    startCursor: Option[String],
    endCursor: Option[String]
)
