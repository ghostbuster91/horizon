package horizon.api

import horizon.auth.AuthenticatedSession

/** Who is asking, as extracted from one incoming HTTP request — a cookie for a human, a
  * bearer token for CI (spec §5's two authentication paths). Unvalidated in the `Bearer`
  * case: a bearer credential can be either a GHE Actions OIDC token or a scoped upload
  * token fallback, and which one it is (and which repository it authorizes) is only
  * decidable once a mutation names the repository it is for — see
  * `horizon.api.resolvers.IngestMutations`, the one place that actually validates it.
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
  */
final case class ViewerContext(identity: RequestIdentity) {

  /** Spec §6's operational rule: "persisted queries for the frontend; ad-hoc queries only
    * for authenticated humans, at a lower rate limit." The rate limit itself is a seam —
    * see `horizon.api.PersistedQueriesWrapper` — but the identity gate is enforced here,
    * once, rather than at every call site that might otherwise forget it.
    */
  def adHocQueriesAllowed: Boolean = identity match {
    case RequestIdentity.Human(_) => true
    case _                        => false
  }
}
