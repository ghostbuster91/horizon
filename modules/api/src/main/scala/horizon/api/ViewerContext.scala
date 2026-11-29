package horizon.api

import zio.query.ZQuery

import horizon.auth.AuthenticatedSession

/** Who is asking, as extracted from one incoming HTTP request — a cookie for a human, a
  * bearer token for CI (spec §5's two authentication paths). Unvalidated in the `Bearer`
  * case: a bearer credential can be either a GHE Actions OIDC token or a scoped upload
  * token fallback, and which one it is (and which repository it authorizes) is only
  * decidable once an ingest operation names the repository it is for — see
  * [[IngestResolver]], the one place that actually validates it.
  */
enum RequestIdentity {
  case Human(session: AuthenticatedSession)
  case Bearer(token: String)
  case Anonymous
}

/** The one piece of ZIO environment this schema carries (`GraphQL[ViewerContext]`).
  *
  * Deliberately thin: the database pool, git mirrors and object store are plain
  * constructor arguments closed over when the root resolvers are built, not part of `R` —
  * they do not vary per request, only the identity does. Keeping `R` to exactly what
  * varies is what lets `caliban.Http4sAdapter.provideSomeLayerFromRequest` build it fresh
  * per request without smuggling connection-pool lifetime through a `ZLayer`.
  *
  * `access` is resolved with the identity, before any resolver runs, so every resolver
  * filters against one fixed answer for the whole request.
  */
final case class ViewerContext(identity: RequestIdentity, access: RepoAccess) {

  /** Spec §6's operational rule: "persisted queries for the frontend; ad-hoc queries only
    * for authenticated humans, at a lower rate limit." Enforced in [[GraphQLApi]].
    */
  def adHocQueriesAllowed: Boolean = identity match {
    case RequestIdentity.Human(_) => true
    case _                        => false
  }
}

object ViewerContext {

  /** The request's [[RepoAccess]], for a resolver to pass into its SQL. */
  val access: ZQuery[ViewerContext, Nothing, RepoAccess] =
    ZQuery.serviceWith[ViewerContext](_.access)
}
