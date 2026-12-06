package horizon.queries

/** Scala.js has no `MessageDigest`, and the browser's SHA-256 (`crypto.subtle.digest`) only
  * answers with a promise, so the extension hashes a query where it sends it.
  */
trait PersistedQueryPlatform
