package horizon.queries

/** A GraphQL document a client sends by hash (Apollo's persisted-query protocol): the hash
  * is the lowercase hex SHA-256 of `text`, which is what `extensions.persistedQuery
  * .sha256Hash` carries and what the api's allowlist is keyed by.
  *
  * Shared by the JVM clients and the browser extension (ADR 0035), which hash it with
  * their own platform's SHA-256: `PersistedQueryPlatform` gives the JVM `hash` and
  * `byHash`, the extension hashes with WebCrypto, which only answers asynchronously.
  */
final case class PersistedQuery(operationName: String, text: String)

object PersistedQuery extends PersistedQueryPlatform
