package horizon.api

/** A failure this module raises on purpose, with a message meant for the GraphQL client —
  * as opposed to a bug surfacing as whatever exception happened to be thrown. Its message
  * is the one a client is shown (`http.GraphQLRoutes.clientFacing`); any other exception
  * reaches the client as Caliban's `Effect failure` and nothing more. So this is the one
  * type every deliberate rejection in `horizon.api` uses, rather than inventing a new
  * exception class per call site.
  */
final case class GraphQLError(message: String) extends RuntimeException(message)
