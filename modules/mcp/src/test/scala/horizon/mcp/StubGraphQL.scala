package horizon.mcp

import cats.effect.IO
import io.circe.parser.parse
import io.circe.{ACursor, JsonObject}

import horizon.client.{GraphQLClient, HorizonApiError}
import horizon.queries.PersistedQuery

/** A Horizon that answers each persisted query from a function of its variables, with the
  * `data` the real API would return — the tools' decoding and numbering are what is under
  * test here; the queries themselves are checked against the real schema in `api`.
  */
object StubGraphQL {

  def apply(answer: PartialFunction[(String, JsonObject), String]): GraphQLClient[IO] =
    new GraphQLClient[IO] {
      def run(query: PersistedQuery, variables: JsonObject): IO[ACursor] =
        answer.lift((query.operationName, variables)) match {
          case None       => IO.raiseError(HorizonApiError(s"unexpected ${query.operationName}"))
          case Some(data) => IO.fromEither(parse(data)).map(_.hcursor)
        }
    }

  val none: GraphQLClient[IO] = apply(PartialFunction.empty)
}
