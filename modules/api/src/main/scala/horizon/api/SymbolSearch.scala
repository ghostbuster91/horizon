package horizon.api

import cats.effect.IO
import skunk.codec.all.*
import skunk.implicits.*
import zio.query.ZQuery

import horizon.db.Codecs
import horizon.scip.Digest128

/** `searchSymbols` (spec §6): a name lookup over `display_name`, the one place spec §3
  * names its trigram index for — "a trigram index is what makes an infix match on a few
  * million display names survivable."
  *
  * No `after` in spec §6's own sketch of this field (unlike every other connection here) —
  * ranked search results do not have a stable keyset to resume from the way an id-ordered
  * list does, so this is `first`-only, same shape `SymbolConnection` as everywhere else.
  */
object SymbolSearch {

  def search(
      args: SearchSymbolsArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, SymbolConnection] =
    ViewerContext.access.flatMap { access =>
      ZQuery.fromZIO(Bridge.task(fetch(env, access, args))(using env.resources.dispatcher)).map {
        rows =>
          SymbolConnection(
            rows
              .map(row => SymbolResolver.build(SymbolHandle.Global(row.hash, row.text, None), env)),
            PageInfo(hasNextPage = false, hasPreviousPage = false, None, None)
          )
      }
    }

  private final case class Row(hash: Digest128, text: String)

  // Below this, `sym.display_name ILIKE '%...%'` can't use the trigram GIN index (it
  // needs at least one 3-character trigram to probe) and falls back to a full table
  // scan over `symbol` — a query this short returns results too broad to be useful
  // anyway, so it's rejected rather than left to degrade performance silently.
  private val MinQueryLength = 3

  private def fetch(env: Env, access: RepoAccess, args: SearchSymbolsArgs): IO[List[Row]] = {
    val trimmed = args.query.trim
    if trimmed.length < MinQueryLength then IO.pure(Nil)
    else {
      val limit   = Pagination.pageSize(args.first)
      val escaped = escapeLike(trimmed)
      env.resources.pool.use(session =>
        session.execute(Statements.search)((escaped, access, trimmed, limit))
      )
    }
  }

  private def escapeLike(raw: String): String =
    raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

  private object Statements {
    // Only surface symbols defined in at least one ready snapshot the viewer can read, so
    // other private repositories' symbol names and package coordinates never leak (spec §5).
    val search: skunk.Query[(String, RepoAccess, String, Int), Row] =
      sql"""SELECT sym.symbol_hash, sym.symbol_text
              FROM symbol sym
             WHERE sym.display_name ILIKE '%' || $text || '%' ESCAPE '\'
               AND EXISTS (
                   SELECT 1
                     FROM definition d
                     JOIN snapshot s ON s.id = d.snapshot_id
                     JOIN repo r ON r.id = s.repo_id
                    WHERE d.symbol_id = sym.id
                      AND s.status = 'ready'
                      AND ${RepoAccess.visible("r")}
               )
             ORDER BY similarity(sym.display_name, $text) DESC
             LIMIT $int4"""
        .query(Codecs.digest128 *: text)
        .map { case (hash, symbolText) => Row(hash, symbolText) }
  }
}
