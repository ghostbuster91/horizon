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
  *
  * A symbol is found by default only where it is defined. With `includeUndefined` the
  * symbols of code Horizon has not indexed are found too (the JDK's, a third-party
  * library's): no snapshot defines them, but their callers name them, and "who still uses
  * `java.util.Date`" starts from the name. Such a hit has no definition; its references
  * are what it is for. Ingest gives it the name search matches on, read off the symbol
  * string (`SnapshotWriter.internSymbols`).
  */
object SymbolSearch {

  def search(
      args: SearchSymbolsArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, SymbolConnection] =
    ViewerContext.access.flatMap { access =>
      ZQuery.fromZIO(Bridge.task(fetch(env, access, args))(using env.resources.runner)).map { rows =>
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
        if args.includeUndefined.contains(true) then
          session.execute(Statements.searchWithUndefined)(
            (access, escaped, access, trimmed, limit)
          )
        else session.execute(Statements.search)((escaped, access, trimmed, limit))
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

    // The same hits as `search`, plus the symbols nothing visible defines but something
    // visible references: the viewer could read the name off that file, so naming it
    // leaks nothing (`SymbolVisibility`).
    //
    // A library symbol is one row per version its callers were built against, and they
    // all lead to the same references (`symbol_key`, spec §2), so an undefined symbol is
    // returned once, as its newest row. It is left out when a version of it is defined
    // among the hits: that hit has the definition, and the same references.
    //
    // Never a symbol without a package (`. .`, spec §7): its string means nothing away
    // from a snapshot, and an undefined one has no place to be named by instead. Nor one
    // of a package without a version (`example.com/m .`, scip-go), whose hash is scoped
    // to its repository the same way (`ScipSymbol.Global.isRepoScoped`).
    //
    // `named` is read three times, so Postgres materializes it and each name match is
    // checked for a definition once.
    val searchWithUndefined: skunk.Query[(RepoAccess, String, RepoAccess, String, Int), Row] =
      sql"""WITH named AS (
              SELECT sym.id, sym.symbol_hash, sym.symbol_text, sym.symbol_key, sym.display_name,
                     sym.is_sentinel_package, sym.pkg_version,
                     ${SymbolVisibility.defined("sym")} AS is_defined
                FROM symbol sym
               WHERE sym.display_name ILIKE '%' || $text || '%' ESCAPE '\'
            ),
            undefined AS (
              SELECT DISTINCT ON (named.symbol_key)
                     named.symbol_hash, named.symbol_text, named.display_name
                FROM named
               WHERE NOT named.is_defined
                 AND NOT named.is_sentinel_package
                 AND named.pkg_version <> '.'
                 AND NOT EXISTS (
                       SELECT 1
                         FROM named other
                        WHERE other.is_defined
                          AND other.symbol_key = named.symbol_key
                     )
                 AND ${SymbolVisibility.referenced("named")}
               ORDER BY named.symbol_key, named.id DESC
            )
            SELECT symbol_hash, symbol_text
              FROM (
                SELECT symbol_hash, symbol_text, display_name, true AS is_defined
                  FROM named
                 WHERE is_defined
                UNION ALL
                SELECT symbol_hash, symbol_text, display_name, false
                  FROM undefined
              ) hit
             ORDER BY similarity(display_name, $text) DESC, is_defined DESC, symbol_text
             LIMIT $int4"""
        .query(Codecs.digest128 *: text)
        .map { case (hash, symbolText) => Row(hash, symbolText) }
  }
}
