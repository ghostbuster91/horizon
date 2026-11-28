package horizon.api

/** A failure this module raises on purpose, with a message meant for the GraphQL client —
  * as opposed to a bug surfacing as whatever exception happened to be thrown. Caliban
  * reports any `Throwable` an effect fails with as the query's error message, so this is
  * the one type every deliberate rejection in `horizon.api` uses, rather than inventing a
  * new exception class per call site.
  */
final case class GraphQLError(message: String) extends RuntimeException(message)
