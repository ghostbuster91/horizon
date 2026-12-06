package horizon.queries

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** The JVM's half of [[PersistedQuery]]: inherited by its companion, so `query.hash` is
  * found without an import.
  */
trait PersistedQueryPlatform {

  extension (query: PersistedQuery) {

    /** Lowercase hex SHA-256 of the query's text. */
    def hash: String =
      MessageDigest
        .getInstance("SHA-256")
        .digest(query.text.getBytes(UTF_8))
        .map(b => f"${b & 0xff}%02x")
        .mkString
  }

  /** The allowlist as the api's persisted-query store takes it: hash → document text. */
  def byHash(queries: List[PersistedQuery]): Map[String, String] =
    queries.map(query => query.hash -> query.text).toMap
}
