package horizon.api

import caliban.*
import caliban.execution.Field
import caliban.schema.ArgBuilder.auto.*
import caliban.schema.Schema.auto.*
import caliban.wrappers.CostEstimation.maxCost
import caliban.wrappers.Wrappers.{maxDepth, maxFields}
import caliban.wrappers.{
  ApolloPersistedQueries,
  Wrapper
}
import zio.{Task, ZIO}

/** Assembles spec §6's schema and spec §6's "operational rules — not optional" around it,
  * in one place so the three limits and persisted-query support are visibly part of
  * building the API, not something bolted on at the HTTP layer where they would be easy to
  * forget on a second route.
  *
  * Caliban is the library precisely because this part — ZQuery batching, complexity
  * analysis, persisted queries — ships with it rather than being hand-rolled (spec §6's
  * own argument for it over Sangria).
  */
object GraphQLApi {

  /** Deep enough for a real navigation query (`repository → snapshot → document →
    * occurrences → symbol → definition → …`) without allowing an attacker-chosen alias
    * chain to nest indefinitely.
    */
  val MaxDepth: Int = 15

  /** A generous ceiling on how many distinct fields one query may select — the blunt
    * instrument next to `maxCost`'s weighted one.
    */
  val MaxFields: Int = 500

  /** Every field costs the same unit under this estimator; what makes the limit
    * meaningful is that Caliban multiplies a list field's cost by its children's, so a
    * deeply-nested set of connections is where this actually bites, not a single flat
    * query.
    */
  val MaxCost: Double = 10000.0

  private def fieldCost(field: Field): Double = 1.0

  def build(env: Env): Task[GraphQL[ViewerContext]] =
    ApolloPersistedQueries.ApolloPersistence.live.map { persistence =>
      val api = graphQL[ViewerContext, Query, Mutation, Unit](
        RootResolver(Roots.query(env), Roots.mutation(env))
      )
      api
        .withWrapper(maxDepth(MaxDepth))
        .withWrapper(maxFields(MaxFields))
        .withWrapper(maxCost(MaxCost, skipForPersistedQueries = true)(fieldCost))
        .withWrapper(ApolloPersistedQueries.wrapper(persistence))
        .withWrapper(adHocGate)
    }

  /** Spec §6: "persisted queries for the frontend; ad-hoc queries only for authenticated
    * humans, at a lower rate limit." The rate limit itself is a seam (no request-rate
    * tracking exists yet — a later addition, not a correctness requirement this module
    * can fake convincingly); the identity gate enforced here is not.
    */
  private val adHocGate: Wrapper.OverallWrapper[ViewerContext] =
    new Wrapper.OverallWrapper[ViewerContext] {
      override def wrap[R1 <: ViewerContext](
          f: GraphQLRequest => ZIO[R1, Nothing, GraphQLResponse[CalibanError]]
      ): GraphQLRequest => ZIO[R1, Nothing, GraphQLResponse[CalibanError]] =
        request => {
          val isAdHoc =
            request.query.isDefined && !request.extensions.exists(_.contains("persistedQuery"))
          ZIO.service[ViewerContext].flatMap { viewer =>
            if isAdHoc && !viewer.adHocQueriesAllowed then
              ZIO.succeed(
                GraphQLResponse(
                  Value.NullValue,
                  List(
                    CalibanError.ValidationError(
                      "Ad-hoc queries require an authenticated human session; the frontend must use a persisted query.",
                      ""
                    )
                  )
                )
              )
            else f(request)
          }
        }
    }
}
