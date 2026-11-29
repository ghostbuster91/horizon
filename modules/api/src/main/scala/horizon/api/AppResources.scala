package horizon.api

import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Resource}
import skunk.Session

import horizon.auth.{GheActionsOidc, GheDeviceAuth, GheOAuth, RepoGrants, TokenCipher}
import horizon.git.GitMirrors
import horizon.objects.ObjectStore

/** Everything a resolver needs that does **not** vary per request: the session pool (one
  * lease borrowed per query, per `DbConfig`'s own comment that the API role is "many short
  * queries" rather than ingest's one-session-per-job), git mirrors for `Document.text`, the
  * object store for occurrence blobs and the presigned-PUT handshake, the GHE Actions OIDC
  * validator `createIndexUpload`/`finalizeIndexUpload` check CI bearer tokens against, and
  * the cipher that opens a session cookie's encrypted GHE token — needed by the HTTP layer
  * to turn a cookie into a [[ViewerContext]], not by any resolver directly — as are
  * `repoGrants`, the cached GHE answer to which private repositories that viewer may read.
  *
  * Built once at startup and closed over by the root resolvers; the only thing that varies
  * per request is [[ViewerContext]], which is why that and not this is the schema's `R`.
  */
final case class AppResources(
    pool: Resource[IO, Session[IO]],
    git: GitMirrors[IO],
    objects: ObjectStore[IO],
    gheActionsOidc: GheActionsOidc,
    gheOAuth: GheOAuth[IO],
    gheDeviceAuth: GheDeviceAuth[IO],
    sessionCipher: TokenCipher,
    repoGrants: RepoGrants[IO]
)(using val ioRuntime: IORuntime)
