package horizon.api

import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Resource}
import org.http4s.Request
import org.http4s.client.Client
import scodec.bits.ByteVector

import horizon.auth.{
  GheActionsOidc,
  GheActionsOidcConfig,
  GheDeviceAuth,
  GheOAuth,
  GheOAuthConfig,
  JwksSource,
  RepoGrants,
  TokenCipher,
  UserId
}
import horizon.db.{Rows, Sessions, TestPostgres}
import horizon.git.{GitMirrors, MirrorRepo}
import horizon.objects.InMemoryObjectStore
import horizon.scip.RepoId

/** A migrated database and an in-memory object store, the same role `AuthHarness`/
  * `IngestHarness` play for their own modules — plus the smallest values that type-check
  * for everything else [[AppResources]] needs. Nothing in this suite exercises GHE OAuth,
  * GHE Actions OIDC, GHE repository grants, or a git mirror for real, so those are doubles
  * that fail loudly if a test ever does reach them, rather than fakes with behaviour of
  * their own. A suite that does need file contents (one that drives the ingest worker end
  * to end) passes its own `git`; one about private repositories passes its own `grants`.
  */
final class ApiHarness(
    val database: TestPostgres.Database,
    val objects: InMemoryObjectStore,
    val git: GitMirrors[IO] = ApiHarness.NoGit,
    val grants: RepoGrants[IO] = ApiHarness.NoGrants
) {

  /** Acquires the session pool once and builds [[Env]] around it for the duration of
    * `use` — the same shape `horizon.api.Main` acquires it in, and the reason this is a
    * method rather than a field: a pool is a `Resource`, not a value to hand out and have
    * re-acquired on every borrow.
    */
  def withResources[A](use: AppResources => IO[A])(using IORuntime): IO[A] =
    resources.use(use)

  /** [[withResources]] as a `Resource`, for a test that holds them open across a server's
    * lifetime rather than one callback.
    */
  def resources(using IORuntime): Resource[IO, AppResources] =
    Sessions.pooled(database.config).map { pool =>
      AppResources(
        pool = pool,
        git = git,
        objects = objects,
        gheActionsOidc = GheActionsOidc.instance(ApiHarness.NoJwks, ApiHarness.OidcConfig),
        gheOAuth = GheOAuth.instance(ApiHarness.NoClient, ApiHarness.OAuthConfig),
        gheDeviceAuth = GheDeviceAuth.instance(ApiHarness.NoClient, ApiHarness.OAuthConfig),
        sessionCipher = TokenCipher.instance(ByteVector.fill(TokenCipher.KeyBytes.toLong)(7)),
        repoGrants = grants
      )
    }

  def withEnv[A](use: Env => IO[A])(using IORuntime): IO[A] =
    withResources(resources => use(Env.live(resources)))

  def repo(org: String, name: String, visibility: String = "internal"): RepoId =
    RepoId(database.withConnection(Rows(_).repo(org, name, visibility)))
}

object ApiHarness {

  def create(name: String, git: GitMirrors[IO] = NoGit): ApiHarness =
    new ApiHarness(
      TestPostgres.migrated(name),
      InMemoryObjectStore.create.unsafeRunSync()(using IORuntime.global),
      git
    )

  private[api] object NoGit extends GitMirrors[IO] {
    override def open(
        repo: MirrorRepo,
        commitSha: String
    ): Resource[IO, horizon.git.GitSnapshot[IO]] =
      Resource.eval(
        IO.raiseError(new UnsupportedOperationException("ApiHarness does not mirror git repos"))
      )
  }

  private[api] object NoGrants extends RepoGrants[IO] {
    override def readablePrivate(user: UserId, accessToken: String): IO[Set[String]] =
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
