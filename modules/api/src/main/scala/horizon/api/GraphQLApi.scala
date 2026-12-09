package horizon.api

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

import caliban.*
import caliban.execution.{ExecutionRequest, Field}
import caliban.parsing.Parser
import caliban.parsing.adt.Document
import caliban.schema.ArgBuilder.auto.*
import caliban.schema.Schema.auto.*
import caliban.wrappers.CostEstimation.maxCost
import caliban.wrappers.Wrappers.{maxDepth, maxFields}
import caliban.wrappers.{ApolloPersistedQueries, Wrapper}
import cats.effect.IO
import scodec.bits.ByteVector
import zio.{Task, UIO, ZIO}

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

  /** The last four are an artifact indexer's (ADR 0037), whose token `ArtifactResolver`
    * checks as `IngestResolver` checks the others'.
    */
  private val CiAllowedRootFields: Set[String] =
    Set(
      "createIndexUpload",
      "finalizeIndexUpload",
      "ingestJob",
      "isIndexed",
      "markRelease",
      "claimArtifactIndex",
      "unexpandedArtifactApprovals",
      "expandArtifactApproval",
      "createArtifactIndexUpload",
      "finalizeArtifactIndexUpload",
      "failArtifactIndex"
    )

  private def fieldCost(field: Field): Double =
    if field.name == "text" || field.name == "searchText" then 50.0 else 1.0

  def build(
      env: Env,
      persistedQueries: Map[String, String] = Map.empty,
      adHocRateLimiter: AdHocRateLimiter[IO] = AdHocRateLimiter.unlimited,
      bearerRateLimiter: RateLimiter[IO, ByteVector] = RateLimiter.unlimited
  ): Task[GraphQL[ViewerContext]] =
    staticPersistence(persistedQueries).map { persistence =>
      val api = graphQL[ViewerContext, Query, Mutation, Unit](
        RootResolver(Roots.query(env), Roots.mutation(env))
      )
      api
        .withWrapper(maxDepth(MaxDepth))
        .withWrapper(maxFields(MaxFields))
        // Never skip cost estimation for persisted queries: every executed document stays
        // bounded by MaxDepth, MaxFields and MaxCost alike.
        .withWrapper(maxCost(MaxCost, skipForPersistedQueries = false)(fieldCost))
        .withWrapper(ciOperationGate)
        .withWrapper(ApolloPersistedQueries.wrapper(persistence))
        .withWrapper(adHocGate(env, adHocRateLimiter, bearerRateLimiter))
    }

  /** Pre-registered persisted-query store only: untrusted callers must never be able to
    * self-register arbitrary query text under a persisted-query hash at runtime.
    */
  private def staticPersistence(
      queries: Map[String, String]
  ): Task[ApolloPersistedQueries.ApolloPersistence] =
    ZIO
      .foreach(queries.toList) { case (hash, text) =>
        ZIO.fromEither(Parser.parseQuery(text)).map(hash -> _)
      }
      .map(_.toMap)
      .map { docs =>
        new ApolloPersistedQueries.ApolloPersistence {
          override def get(hash: String): UIO[Option[Document]]      = ZIO.succeed(docs.get(hash))
          override def add(hash: String, query: Document): UIO[Unit] = ZIO.unit
        }
      }

  /** Spec §6: "persisted queries for the frontend; ad-hoc queries only for authenticated
    * humans, at a lower rate limit."
    *
    * Any request carrying raw `query` text is treated as ad-hoc even when
    * `extensions.persistedQuery` is also present — otherwise an anonymous client could
    * attach a `persistedQuery` extension alongside arbitrary query text to bypass this
    * gate. Pure hash-only lookups (`query` absent + `persistedQuery` extension present)
    * resolve only against the pre-registered allowlist above.
    *
    * Unvalidated `Bearer` requests are allowed past this gate *only* into
    * [[ciOperationGate]], which restricts them to the four CI control-plane operations
    * that authenticate the bearer token before touching data.
    */
  private def adHocGate(
      env: Env,
      rateLimiter: AdHocRateLimiter[IO],
      bearerRateLimiter: RateLimiter[IO, ByteVector]
  ): Wrapper.OverallWrapper[ViewerContext] =
    new Wrapper.OverallWrapper[ViewerContext] {
      override val priority: Int = 100

      override def wrap[R1 <: ViewerContext](
          f: GraphQLRequest => ZIO[R1, Nothing, GraphQLResponse[CalibanError]]
      ): GraphQLRequest => ZIO[R1, Nothing, GraphQLResponse[CalibanError]] =
        request => {
          val isPersistedLookup =
            request.query.isEmpty && request.extensions.exists(_.contains("persistedQuery"))
          if isPersistedLookup then f(request)
          else
            ZIO.service[ViewerContext].flatMap { viewer =>
              viewer.identity match {
                case RequestIdentity.Human(session) =>
                  Bridge
                    .task(rateLimiter.allow(session.userId))(using env.resources.runner)
                    .catchAll(_ => ZIO.succeed(true))
                    .flatMap {
                      case true  => f(request)
                      case false =>
                        ZIO.succeed(
                          GraphQLResponse(
                            Value.NullValue,
                            List(
                              CalibanError.ValidationError(
                                "Ad-hoc query rate limit exceeded; try again shortly or use a persisted query.",
                                ""
                              )
                            )
                          )
                        )
                    }
                case RequestIdentity.Bearer(token) =>
                  val key = ByteVector.view(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(UTF_8))
                  )
                  Bridge
                    .task(bearerRateLimiter.allow(key))(using env.resources.runner)
                    .catchAll(_ => ZIO.succeed(true))
                    .flatMap {
                      case true  => f(request)
                      case false =>
                        ZIO.succeed(
                          GraphQLResponse(
                            Value.NullValue,
                            List(
                              CalibanError.ValidationError(
                                "CI bearer rate limit exceeded; try again shortly.",
                                ""
                              )
                            )
                          )
                        )
                    }
                case RequestIdentity.Anonymous =>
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
              }
            }
        }
    }

  /** Restricts `Bearer` callers (whose token is validated per-repository inside
    * [[IngestResolver]]) to a single CI ingest control-plane operation per request so an
    * attacker cannot bypass [[adHocGate]] on navigation queries or bundle hundreds of
    * aliased ingest fields to amplify Argon2id/OIDC verification.
    */
  private val ciOperationGate: Wrapper.ValidationWrapper[ViewerContext] =
    new Wrapper.ValidationWrapper[ViewerContext] {
      override def wrap[R1 <: ViewerContext](
          f: Document => ZIO[R1, CalibanError.ValidationError, ExecutionRequest]
      ): Document => ZIO[R1, CalibanError.ValidationError, ExecutionRequest] =
        document =>
          f(document).flatMap { executionRequest =>
            ZIO.service[ViewerContext].flatMap { viewer =>
              viewer.identity match {
                case RequestIdentity.Bearer(_) =>
                  val roots = executionRequest.field.fields.map(_.name)
                  if roots.size == 1 && CiAllowedRootFields.contains(roots.head) then
                    ZIO.succeed(executionRequest)
                  else if roots.nonEmpty && roots.forall(CiAllowedRootFields.contains) then
                    ZIO.fail(
                      CalibanError.ValidationError(
                        "CI bearer requests may only invoke one ingest control-plane field per request.",
                        ""
                      )
                    )
                  else
                    ZIO.fail(
                      CalibanError.ValidationError(
                        "CI bearer credentials may only invoke ingest control-plane operations.",
                        ""
                      )
                    )
                case _ => ZIO.succeed(executionRequest)
              }
            }
          }
    }
}
