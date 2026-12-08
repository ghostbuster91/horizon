package horizon.api

import cats.effect.{IO, Resource}
import skunk.Session

import horizon.auth.{
  GheActionsOidc,
  GheDeviceAuth,
  GheOAuth,
  GheRepositoryLookup,
  RepoGrants,
  SyncRepositories,
  TokenCipher
}
import horizon.objects.ObjectStore

/** Everything a resolver needs that does **not** vary per request: the session pool (one
  * lease borrowed per query, per `DbConfig`'s own comment that the API role is "many short
  * queries" rather than ingest's one-session-per-job), the object store for occurrence
  * blobs, source text (ADR 0014) and the presigned-PUT handshake, the GHE Actions OIDC
  * validator `createIndexUpload`/`finalizeIndexUpload` check CI bearer tokens against, and
  * the cipher that opens a session cookie's encrypted GHE token — needed by the HTTP layer
  * to turn a cookie into a [[ViewerContext]], not by any resolver directly — as are
  * `repoGrants`, the cached GHE answer to which private repositories that viewer may read.
  * `gheRepositories` asks GHE, with an uploader's own token, how visible a repository is
  * and whether they may push to it (ADR 0018). `syncRepositories` asks GHE, as Horizon's
  * App, which repositories may upload for the rest of their organization (ADR 0029).
  * `runner` is how a resolver's `IO` runs under Caliban's ZIO ([[Bridge.task]]), with the
  * request's log fields and span. `requests` is what the HTTP layer logs and measures each
  * request with (ADR 0032).
  *
  * Built once at startup and closed over by the root resolvers; the only thing that varies
  * per request is [[ViewerContext]], which is why that and not this is the schema's `R`.
  */
final case class AppResources(
    pool: Resource[IO, Session[IO]],
    objects: ObjectStore[IO],
    gheActionsOidc: GheActionsOidc,
    gheOAuth: GheOAuth[IO],
    gheDeviceAuth: GheDeviceAuth[IO],
    sessionCipher: TokenCipher,
    repoGrants: RepoGrants[IO],
    gheRepositories: GheRepositoryLookup[IO],
    syncRepositories: SyncRepositories[IO],
    runner: Bridge.Runner,
    requests: http.RequestTelemetry,
    /** The GHE logins, in lower case, of those who may approve libraries for indexing
      * (ADR 0037). Nobody, unless `HORIZON_ADMIN_LOGINS` names them.
      */
    admins: Set[String] = Set.empty,
    /** Where a location opens on the web: its code host, and Horizon's viewer (ADR 0047). */
    links: Links = Links.local
)
