package horizon.resolution

import cats.effect.IO
import cats.syntax.all.*
import skunk.*
import skunk.codec.all.*
import skunk.data.Arr
import skunk.implicits.*

import horizon.db.{Codecs, SymbolId}
import horizon.scip.{Digest128, RepoId, ScipSymbol, SymbolKeys}

/** A symbol's names (ADR 0051): its own package, and the packages aliased to it.
  *
  * A repository says which package names are one package: a library's builds for two Scala
  * versions or two platforms, a registry's bundle and the namespace it carries. The same
  * scheme and descriptors under each of those names are found when a query runs. No
  * `symbol` row and no posting is written for an alias, and nothing is re-keyed when one
  * comes or goes.
  *
  * The database says which keys those are: its `symbol_twin` view pairs two `symbol` rows
  * of one `name_key` (the scheme and descriptors, `SymbolKeys.nameKey`) whose packages
  * `package_alias` pairs, an alias being in force while a snapshot resolution reads holds
  * it and provides one of the two names. So a name nothing has indexed a symbol under is
  * not among them, and nothing could be found under it. Reading the view takes no ACL. An
  * alias joins keys, and every row a key then finds is still filtered by the viewer's
  * access.
  *
  * A statement that follows names itself joins the view, as the implementations walk
  * does; what is asked here is for the callers that take the keys and go on in Scala.
  * Either way a package's aliases are asked for by its name (V25), never by joining
  * `package_alias` on it: Postgres does not push a join clause into that view, and reads
  * every alias in force instead. Keys travel to the database as hex in a text array,
  * since Skunk has no array of `bytea`.
  */
final class SymbolNames private (session: Session[IO]) {

  /** For each key, the keys of the same symbol under the names aliased to its package:
    * one step, the pairs that name this package and not the pairs of those. A key with no
    * alias, a sentinel symbol's among them, is absent.
    */
  def aliasKeys(keys: List[Digest128]): IO[Map[Digest128, Set[Digest128]]] =
    aliased(keys, definedOnly = false)

  /** Every key references and the implementations walk take for each key (decision 6):
    * the key itself, the same descriptors under each aliased name, and, where one of those
    * names defines the symbol, under the names aliased to that one too. That is how a
    * consumer of one bundle sees the consumers of another: through the namespace's
    * package, which defines the shape.
    */
  def expand(keys: List[Digest128]): IO[Map[Digest128, Set[Digest128]]] =
    for {
      direct  <- aliasKeys(keys)
      through <- aliased(direct.values.flatten.toList.distinct, definedOnly = true)
    } yield keys.distinct.map { key =>
      val names = direct.getOrElse(key, Set.empty)
      key -> (Set(key) ++ names ++ names.flatMap(through.getOrElse(_, Set.empty)))
    }.toMap

  /** For a symbol of a package at a version, the ids of the same scheme and descriptors
    * under each package and version that one is stated to carry (decision 8): what the
    * exact step looks up after the symbol's own string missed. The answer through one is
    * exact, since the producer says it is the same code at that version.
    *
    * Only the symbols some index has named have a row, so a copy nothing has indexed finds
    * nothing here.
    */
  def carried(symbols: List[(SymbolId, ScipSymbol.Global)]): IO[Map[SymbolId, List[SymbolId]]] = {
    val packages = symbols.map((_, symbol) => (symbol.packageName, symbol.packageVersion)).distinct
    if packages.isEmpty then IO.pure(Map.empty)
    else
      for {
        copies <- session.execute(SymbolNamesStatements.copies)(
                    (Arr.fromFoldable(packages.map(_._1)), Arr.fromFoldable(packages.map(_._2)))
                  )
        byCarrier = copies.groupMap(c => (c._1, c._2))(c => (c._3, c._4))
        hashes    =
          symbols.flatMap { (id, symbol) =>
            byCarrier
              .getOrElse((symbol.packageName, symbol.packageVersion), Nil)
              .map { (name, version) =>
                // A copy names real versions, so no hash here is repository-scoped.
                id -> (SymbolKeys.symbolHash(symbol.under(name, version), RepoId(0L)): Digest128)
              }
          }
        ids <- SymbolNames
                 .chunked(hashes.map(_._2).distinct)(chunk =>
                   session.execute(SymbolNamesStatements.byHash)(SymbolNames.hex(chunk))
                 )
                 .map(_.toMap)
      } yield hashes.groupMap(_._1)(_._2).view.mapValues(_.flatMap(ids.get)).toMap
  }

  private def aliased(
      keys: List[Digest128],
      definedOnly: Boolean
  ): IO[Map[Digest128, Set[Digest128]]] =
    SymbolNames
      .chunked(keys.distinct)(chunk =>
        session.execute(SymbolNamesStatements.twins)((SymbolNames.hex(chunk), definedOnly))
      )
      .map(_.groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap)
}

object SymbolNames {

  def sql(session: Session[IO]): SymbolNames = new SymbolNames(session)

  /** Keys as a statement takes them: see [[decoded]]. */
  def hex(keys: Iterable[Digest128]): Arr[String] = Arr.fromFoldable(keys.map(_.toHex).toList)

  /** The SQL that turns [[hex]]'s parameter back into keys: a relation of one `bytea`
    * column named `key`.
    */
  val decoded: Fragment[Arr[String]] =
    sql"(SELECT decode(k.hex, 'hex') AS key FROM unnest(${_text}) AS k(hex))"

  /** The symbol a `symbol` row stores, when it is the global symbol it was stored as. */
  def global(text: String): Option[ScipSymbol.Global] =
    ScipSymbol.parse(text) match {
      case Right(symbol: ScipSymbol.Global) => Some(symbol)
      case _                                => None
    }

  /** Whether some `ready` snapshot defines a symbol of the key the SQL expression `key`
    * names: what lets a name pass its own aliases on (decision 6), in a statement that
    * follows names itself.
    */
  def defined(key: String): Fragment[Void] =
    sql"""EXISTS (
            SELECT 1
              FROM symbol own
              JOIN definition d ON d.symbol_id = own.id
              JOIN snapshot s   ON s.id = d.snapshot_id AND s.status = 'ready'
             WHERE own.symbol_key = #$key
          )"""

  /** Keys per statement. A type with a hundred thousand subtypes walks through here, and
    * one array of them all would be one very long parameter.
    */
  private val ChunkSize: Int = 10_000

  private[resolution] def chunked[A, B](items: List[A])(run: List[A] => IO[List[B]]): IO[List[B]] =
    items.grouped(ChunkSize).toList.flatTraverse(run)
}

private object SymbolNamesStatements {

  /** Each key with the key of the same symbol under a name aliased to its package, one
    * step. With the flag, only for a key some `ready` snapshot defines.
    *
    * `symbol_twin`'s rule, written out, because that view asks for a package's aliases
    * once for every symbol it starts from, and the keys of a file or of a hierarchy are
    * thousands of symbols of a handful of packages. Here the aliases are asked for once
    * for each package (`names`), by name as the view asks (V25). `MATERIALIZED` is what
    * keeps it once: inlined, the planner joins the packages back to the symbols first.
    */
  val twins: Query[(Arr[String], Boolean), (Digest128, Digest128)] =
    sql"""WITH asked AS (
            SELECT sym.symbol_key AS key, sym.name_key, sym.pkg_name
              FROM ${SymbolNames.decoded} keys
              JOIN symbol sym ON sym.symbol_key = keys.key
             WHERE NOT sym.is_sentinel_package
               AND (NOT $bool OR ${SymbolNames.defined("sym.symbol_key")})
          ),
          names AS MATERIALIZED (
            SELECT pkg.pkg_name AS name, aliased.alias
              FROM (SELECT DISTINCT pkg_name FROM asked) pkg
             CROSS JOIN LATERAL (
                   SELECT DISTINCT a.alias FROM package_alias a WHERE a.name = pkg.pkg_name
                 ) aliased
          )
          SELECT DISTINCT asked.key, twin.symbol_key
            FROM asked
            JOIN names ON names.name = asked.pkg_name
            JOIN symbol twin ON twin.name_key = asked.name_key AND twin.pkg_name = names.alias
           WHERE NOT twin.is_sentinel_package"""
      .query(Codecs.digest128 *: Codecs.digest128)

  /** The copies in force for the listed packages: `(carrier, its version, carried, its
    * version)`.
    */
  val copies: Query[(Arr[String], Arr[String]), (String, String, String, String)] =
    sql"""SELECT DISTINCT c.name_a, c.version_a, c.name_b, c.version_b
            FROM package_copy_in_force c
            JOIN unnest(${_text}, ${_text}) AS wanted(name, version)
              ON wanted.name = c.name_a AND wanted.version = c.version_a"""
      .query(text *: text *: text *: text)

  val byHash: Query[Arr[String], (Digest128, SymbolId)] =
    sql"""SELECT symbol_hash, id FROM symbol
           WHERE symbol_hash IN (SELECT key FROM ${SymbolNames.decoded} keys)"""
      .query(Codecs.digest128 *: Codecs.symbolId)
}
