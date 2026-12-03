package horizon.api

import scala.concurrent.duration.*

import cats.effect.std.Dispatcher
import cats.effect.{ExitCode, IO, IOApp, Resource}
import cats.syntax.semigroupk.*
import com.comcast.ip4s.*
import fs2.io.net.Network
import org.http4s.HttpRoutes
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.Router
import org.http4s.server.middleware.ErrorAction
import org.slf4j.LoggerFactory
import scodec.bits.ByteVector
import skunk.Session
import zio.interop.catz.*
import zio.{Task, ZIO}

import horizon.api.http.{
  CorsPolicy,
  DeviceLoginRoutes,
  GheWebhookRoutes,
  GraphQLRoutes,
  HealthRoutes,
  HomeRoutes,
  LoginRoutes
}
import horizon.auth.{
  CipherKeys,
  GheActionsOidc,
  GheDeviceAuth,
  GheOAuth,
  GheRepositories,
  GheRepositoryLookup,
  JwksSource,
  KeyWrapping,
  RepoGrants,
  SyncRepositories,
  TokenCipher
}
import horizon.db.{Migrations, Sessions}
import horizon.objects.{ObjectStore, S3ObjectStore}
import horizon.queries.{LspQueries, McpQueries}

/** The `api` role of spec §4's "one binary, two roles" (`horizon.ingest.Main` is the
  * other). Loads [[ApiConfig]] from the environment, builds the resources spec §6's
  * schema needs the same way `ingest.Main` builds the worker's, and serves HTTP forever.
  *
  * Caliban's core is ZIO; everything this process otherwise builds (the session pool, the
  * object store, the ember client) is cats-effect, same as every other module
  * in this codebase. Rather than rewrite any of that in ZIO, the whole server runs as one
  * `zio.Task` (`http4s-ember-server` works over any `F[_]: Async`, and `zio-interop-cats`
  * supplies `Async[Task]`) and this `IOApp` crosses into it exactly once, at the boundary,
  * via `Bridge.toIO`, which keeps that crossing cancellable so SIGTERM stops the server.
  * Everywhere else in this module the crossing runs the other way (a resolver lifting one
  * `IO` call into the `ZQuery`/`Task` Caliban is already running).
  */
object Main extends IOApp {

  private val logger = LoggerFactory.getLogger("horizon.api.Main")

  override def run(args: List[String]): IO[ExitCode] =
    serve

  /** The role itself, for callers that are not this `IOApp` — the unified CLI's `horizon
    * api`. It needs nothing from the `IOApp` it runs in: the `Dispatcher` every `Bridge`
    * crossing runs through is acquired inside this `IO`, on whatever runtime runs it.
    */
  val serve: IO[ExitCode] =
    ApiConfig.fromEnv.load[IO].flatMap(startServer)

  private def startServer(config: ApiConfig): IO[ExitCode] =
    for {
      migrated <- Migrations.run(config.db)
      _        <-
        IO(
          logger.info(
            s"Database migrations ready (applied=${migrated.applied}, version=${migrated.schemaVersion.getOrElse("none")})"
          )
        )
      limiter <- AdHocRateLimiter.instance(
                   config.adHocRateLimitPerMinute,
                   config.adHocRateLimitBurst
                 )
      bearerLimiter <- RateLimiter.instance[ByteVector](permitsPerMinute = 120, burst = 30)
      deviceLimiter <- DeviceLoginRoutes.RateLimiters.default
      _             <- resources(config).use { appResources =>
             val env                = Env.live(appResources)
             val server: Task[Unit] =
               GraphQLRoutes
                 .build(
                   appResources,
                   env,
                   GraphQLRoutes.DefaultApiPath,
                   persistedQueries = PersistedQueries,
                   adHocRateLimiter = limiter,
                   bearerRateLimiter = bearerLimiter
                 )
                 .flatMap(mounted => serveHttp(config, appResources, mounted, deviceLimiter))
             IO(logger.info(s"Starting Horizon API server on 0.0.0.0:${config.httpPort}")) *>
               IO(
                 logger.info(
                   if config.gheWebhookSecret.isDefined then
                     "GHE webhook enabled on POST /webhooks/ghe"
                   else
                     "GHE webhook disabled (HORIZON_GHE_WEBHOOK_SECRET is unset): a repository's visibility changes only when it uploads"
                 )
               ) *>
               IO(
                 logger.info(
                   config.syncApps.fold(
                     "No GHE Apps (HORIZON_GHE_SYNC_APP_ID is unset): no repository uploads for another"
                   )(apps =>
                     s"Sync repositories enabled (sync App ${apps.sync.appId}, reader App ${apps.reader.appId})"
                   )
                 )
               ) *>
               Bridge.toIO(server)
           }
    } yield ExitCode.Success

  /** Every query a shipped client sends by hash: the editor's (ADR 0010) and the agent's
    * (ADR 0011). End-to-end suites mount exactly this, so a query left out fails them.
    */
  val PersistedQueries: Map[String, String] = LspQueries.byHash ++ McpQueries.byHash

  private def serveHttp(
      config: ApiConfig,
      appResources: AppResources,
      mounted: GraphQLRoutes.Mounted,
      deviceLimiter: DeviceLoginRoutes.RateLimiters
  ): Task[Unit] = {
    given Network[Task] = Network.forAsync[Task]
    // Without a secret there is nothing to check a delivery against, so no endpoint.
    val webhook = config.gheWebhookSecret.fold(HttpRoutes.empty[Task])(
      GheWebhookRoutes.routes(appResources, _)
    )
    val rootRoutes = HomeRoutes.routes <+>
      HealthRoutes.routes(appResources) <+>
      LoginRoutes.routes(appResources, secureCookies = !config.insecureCookies) <+>
      DeviceLoginRoutes.routes(appResources, deviceLimiter) <+>
      webhook
    val routes: HttpRoutes[Task] = Router(
      s"/${GraphQLRoutes.DefaultApiPath}" -> mounted.graphql,
      "/graphiql"                         -> mounted.graphiql,
      "/"                                 -> rootRoutes
    )
    // Without this a route that fails surfaces only as a bare 500: ember's own error
    // handler logs nothing through our SLF4J config, so the failure would leave no trace.
    val logged = ErrorAction.log(
      routes.orNotFound,
      messageFailureLogAction = (t, msg) => ZIO.succeed(logger.debug(msg, t)),
      serviceErrorLogAction = (t, msg) => ZIO.succeed(logger.error(msg, t))
    )
    val httpApp = CorsPolicy.wrap(logged, config.corsAllowedOrigins)
    EmberServerBuilder
      .default[Task]
      .withHost(host"0.0.0.0")
      .withPort(Port.fromInt(config.httpPort).get)
      .withHttpApp(httpApp)
      .build
      .useForever
  }

  private val MaxResponseHeaderBytes: Int = 64 * 1024

  private type Resources = (Resource[IO, Session[IO]], ObjectStore[IO], Client[IO])

  private def resources(config: ApiConfig): Resource[IO, AppResources] =
    for {
      (pool, objects, client) <- bundled(config)
      jwks                    <- Resource.eval(
                JwksSource.instance(client, config.gheActionsOidc.jwksUri, 10.minutes)
              )
      grants <- Resource.eval(
                  RepoGrants.instance(
                    GheRepositories.instance(client, config.gheOAuth.apiBase),
                    (user, failure) =>
                      IO(
                        logger.warn(
                          s"GHE repository grants for user ${user.value} failed; denying private repositories",
                          failure
                        )
                      )
                  )
                )
      // The session cipher's data keys, unwrapped by the master key once here (ADR 0024).
      // A master that cannot unwrap them fails the start, as a key of the wrong width did.
      wrapping <- KeyWrapping.instance(config.sessionCipher)
      // Sync repositories (ADR 0029) exist only where Horizon has its own two GHE Apps.
      syncRepositories <- Resource.eval(
                            config.syncApps.fold(IO.pure(SyncRepositories.disabled))(
                              SyncRepositories.instance(client, config.gheOAuth.apiBase, _)
                            )
                          )
      cipherKeys <- Resource.eval(
                      CipherKeys.stored(
                        pool,
                        wrapping,
                        failure =>
                          IO(
                            logger.warn(
                              "Reloading the session cipher keys failed; keeping the keys in hand",
                              failure
                            )
                          )
                      )
                    )
      // Acquired last so it is released first: whatever a resolver still has in flight is
      // cancelled while the session pool it leases from is still open.
      dispatcher <- Dispatcher.parallel[IO]
    } yield AppResources(
      pool,
      objects,
      GheActionsOidc.instance(jwks, config.gheActionsOidc),
      GheOAuth.instance(client, config.gheOAuth),
      GheDeviceAuth.instance(client, config.gheOAuth),
      TokenCipher.instance(cipherKeys),
      grants,
      GheRepositoryLookup.instance(client, config.gheOAuth.apiBase),
      syncRepositories,
      dispatcher
    )

  private def bundled(config: ApiConfig): Resource[IO, Resources] =
    for {
      pool    <- Sessions.pooled(config.db)
      objects <- S3ObjectStore.instance(config.s3)
      // github.com's OAuth token response carries more than Ember's default 4 KiB of
      // headers (CSP and friends); at the default, every login failed at the code exchange.
      client <- EmberClientBuilder
                  .default[IO]
                  .withMaxResponseHeaderSize(MaxResponseHeaderBytes)
                  .build
    } yield (pool, objects, client)
}
