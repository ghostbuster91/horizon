package horizon.api

import cats.effect.std.Dispatcher
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import org.http4s.Request
import org.http4s.client.Client
import org.typelevel.otel4s.trace.Tracer
import scodec.bits.ByteVector

import horizon.auth.{
  CipherKeys,
  DataKey,
  GheAccountId,
  GheActionsOidc,
  GheActionsOidcConfig,
  GheDeviceAuth,
  GheGrants,
  GheOAuth,
  GheOAuthConfig,
  GheRepository,
  GheRepositoryLookup,
  JwksSource,
  RepoGrants,
  SyncRepositories,
  TokenCipher,
  UserId
}
import horizon.db.{GheRepoId, Rows, Sessions, TestPostgres, Visibility}
import horizon.objects.InMemoryObjectStore
import horizon.scip.RepoId
import horizon.telemetry.LogContext

/** A migrated database and an in-memory object store, the same role `AuthHarness`/
  * `IngestHarness` play for their own modules — plus the smallest values that type-check
  * for everything else [[AppResources]] needs. Nothing in this suite exercises GHE OAuth,
  * GHE Actions OIDC or GHE repository grants for real, so those are doubles that fail
  * loudly if a test ever does reach them, rather than fakes with behaviour of their own. A
  * suite about private repositories passes its own `grants`; one that uploads passes the
  * `gheRepositories` an upload asks for the repository's visibility (ADR 0018).
  */
final class ApiHarness(
    val database: TestPostgres.Database,
    val objects: InMemoryObjectStore,
    val grants: RepoGrants[IO] = ApiHarness.NoGrants,
    val gheRepositories: GheRepositoryLookup[IO] = ApiHarness.NoGheRepositories,
    val syncRepositories: SyncRepositories[IO] = SyncRepositories.disabled,
    val admins: Set[String] = Set.empty,
    val links: Links = Links.local
) {

  /** Acquires the session pool once and builds [[Env]] around it for the duration of
    * `use` — the same shape `horizon.api.Main` acquires it in, and the reason this is a
    * method rather than a field: a pool is a `Resource`, not a value to hand out and have
    * re-acquired on every borrow.
    */
  def withResources[A](use: AppResources => IO[A]): IO[A] =
    resources.use(use)

  /** [[withResources]] as a `Resource`, for a test that holds them open across a server's
    * lifetime rather than one callback.
    */
  def resources: Resource[IO, AppResources] =
    (Sessions.pooled(database.config), Dispatcher.parallel[IO]).tupled.map { (pool, dispatcher) =>
      AppResources(
        pool = pool,
        objects = objects,
        gheActionsOidc = GheActionsOidc.instance(ApiHarness.NoJwks, ApiHarness.OidcConfig),
        gheOAuth = GheOAuth.instance(ApiHarness.NoClient, ApiHarness.OAuthConfig),
        gheDeviceAuth = GheDeviceAuth.instance(ApiHarness.NoClient, ApiHarness.OAuthConfig),
        sessionCipher =
          TokenCipher.instance(CipherKeys.fixed(ByteVector.fill(DataKey.Bytes.toLong)(7))),
        repoGrants = grants,
        gheRepositories = gheRepositories,
        syncRepositories = syncRepositories,
        runner = ApiHarness.runner(dispatcher),
        requests = horizon.api.http.RequestTelemetry.noop,
        admins = admins,
        links = links
      )
    }

  def withEnv[A](use: Env => IO[A]): IO[A] =
    withResources(resources => use(Env.live(resources)))

  def repo(org: String, name: String, visibility: String = "internal"): RepoId =
    RepoId(database.withConnection(Rows(_).repo(org, name, visibility)))
}

object ApiHarness {

  /** Runs bridged `IO` with no log fields and no tracing: what a suite not about either uses. */
  def runner(dispatcher: Dispatcher[IO]): Bridge.Runner =
    Bridge.Runner(dispatcher, LogContext.detached, Tracer.noop[IO])

  def create(
      name: String,
      gheRepositories: GheRepositoryLookup[IO] = NoGheRepositories
  ): ApiHarness =
    new ApiHarness(
      TestPostgres.migrated(name),
      InMemoryObjectStore.unsafeCreate,
      gheRepositories = gheRepositories
    )

  private[api] object NoGheRepositories extends GheRepositoryLookup[IO] {
    override def describe(
        accessToken: String,
        owner: String,
        name: String
    ): IO[Option[GheRepository]] =
      IO.raiseError(new UnsupportedOperationException("ApiHarness does not reach GHE"))
  }

  /** GHE as an uploader sees it: every repository exists, with `visibility`, and the token's
    * owner may push to it, whatever the token.
    */
  def gheSaying(visibility: Visibility): GheRepositoryLookup[IO] =
    new GheRepositoryLookup[IO] {
      override def describe(
          accessToken: String,
          owner: String,
          name: String
      ): IO[Option[GheRepository]] =
        IO.pure(
          Some(
            GheRepository(
              gheIdOf(owner, name),
              s"$owner/$name",
              visibility,
              canPush = true,
              defaultBranch = "main",
              ownerId = ownerIdOf(owner)
            )
          )
        )
    }

  /** The id [[gheSaying]]'s GHE has for a repository: its own for every name, the same
    * each time it is asked.
    */
  def gheIdOf(owner: String, name: String): GheRepoId =
    GheRepoId(s"$owner/$name".toLowerCase.hashCode.toLong & 0x7fffffffL)

  /** GHE's id for the organization `owner`, the same each time it is asked. */
  def ownerIdOf(owner: String): GheAccountId =
    GheAccountId(owner.toLowerCase.hashCode.toLong & 0x7fffffffL)

  private[api] object NoGrants extends RepoGrants[IO] {
    override def readablePrivate(user: UserId, accessToken: String): IO[GheGrants] =
      IO.raiseError(new UnsupportedOperationException("ApiHarness does not reach GHE"))
  }

  private val NoClient: Client[IO] =
    Client[IO] { (_: Request[IO]) =>
      Resource.eval(
        IO.raiseError(new UnsupportedOperationException("ApiHarness does not reach GHE"))
      )
    }

  private object NoJwks extends JwksSource[IO] {
    override def current: IO[com.nimbusds.jose.jwk.JWKSet] =
      IO.raiseError(new UnsupportedOperationException("ApiHarness has no JWKS to fetch"))
    override def forceRefresh: IO[com.nimbusds.jose.jwk.JWKSet] = current
  }

  private val OAuthConfig = GheOAuthConfig(
    host = org.http4s.Uri.unsafeFromString("https://ghe.example.com"),
    apiBase = org.http4s.Uri.unsafeFromString("https://ghe.example.com/api/v3"),
    clientId = "test-client",
    clientSecret = "test-secret",
    redirectUri = org.http4s.Uri.unsafeFromString("https://horizon.example.com/callback"),
    scopes = List("read:user")
  )

  private val OidcConfig = GheActionsOidcConfig(
    issuer = "https://ghe.example.com",
    audience = "horizon",
    jwksUri = org.http4s.Uri.unsafeFromString("https://ghe.example.com/jwks")
  )
}
