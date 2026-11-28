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
    ZQuery.fromZIO(Bridge.task(fetch(env, args))(using env.resources.ioRuntime)).map { rows =>
      SymbolConnection(
        rows.map(row => SymbolResolver.build(SymbolHandle.Global(row.hash, row.text, None), env)),
        PageInfo(hasNextPage = false, hasPreviousPage = false, None, None)
      )
    }

  private final case class Row(hash: Digest128, text: String)

  private def fetch(env: Env, args: SearchSymbolsArgs): IO[List[Row]] = {
    val limit = Pagination.pageSize(args.first)
    env.resources.pool.use(session =>
      session.execute(Statements.search)((args.query, args.query, limit))
    )
  }

  private object Statements {
    val search: skunk.Query[(String, String, Int), Row] =
      sql"""SELECT symbol_hash, symbol_text FROM symbol
             WHERE display_name ILIKE '%' || $text || '%'
             ORDER BY similarity(display_name, $text) DESC
             LIMIT $int4"""
        .query(Codecs.digest128 *: text)
        .map { case (hash, symbolText) => Row(hash, symbolText) }
  }
}
