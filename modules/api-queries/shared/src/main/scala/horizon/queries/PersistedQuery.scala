package horizon.queries

/** A GraphQL document a client sends by hash (Apollo's persisted-query protocol): the hash
  * is the lowercase hex SHA-256 of `text`, which is what `extensions.persistedQuery
  * .sha256Hash` carries and what the api's allowlist is keyed by.
  *
  * Shared by the JVM clients and the web ones (ADR 0035, 0041). Only the JVM hashes:
  * `PersistedQueryPlatform` gives it `hash` and `byHash`, and the extension and the admin
  * panel ask the api for its hashes instead ([[CatalogPath]], ADR 0042).
  */
final case class PersistedQuery(operationName: String, text: String)

object PersistedQuery extends PersistedQueryPlatform {

  /** Where the api lists the hash of every query it registered (ADR 0042), as
    * `{"queries": {"<operationName>": "<sha-256>", …}}`: how the web clients learn a
    * query's hash rather than computing it.
    */
  val CatalogPath: String = "/api/persisted-queries"
}
