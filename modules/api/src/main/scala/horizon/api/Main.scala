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
import scodec.bits.ByteVector
import skunk.Session
import zio.interop.catz.*
import zio.{Task, ZIO}

import horizon.api.http.{
  AdminRoutes,
  CorsPolicy,
  DeviceLoginRoutes,
  GheWebhookRoutes,
  GraphQLRoutes,
  HealthRoutes,
  HomeRoutes,
  LoginRoutes,
  PersistedQueryRoutes,
  RequestTelemetry,
  ViewerRoutes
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
import horizon.queries.{AdminQueries, BrowserQueries, LspQueries, McpQueries, PersistedQuery}
import horizon.telemetry.{Log, LogContext, Telemetry}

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

  override def run(args: List[String]): IO[ExitCode] =
    Telemetry.fromEnv("horizon-api", Option(runtime).map(_.metrics)).use(serveWith)

  /** The role itself, for callers that are not this `IOApp` — the unified CLI's `horizon
    * api`. It needs nothing from the `IOApp` it runs in: the `Dispatcher` every `Bridge`
    * crossing runs through is acquired inside this `IO`, on whatever runtime runs it.
    */
  val serve: IO[ExitCode] =
    Telemetry.fromEnv("horizon-api").use(serveWith)

  /** The role, tracing and measuring through `telemetry` (ADR 0032): [[serve]] builds it
    * from the environment; a deployment's own entrypoint may hand in another.
    */
  def serveWith(telemetry: Telemetry): IO[ExitCode] =
    for {
      config  <- ApiConfig.fromEnv.load[IO]
      context <- LogContext.instance(telemetry.tracer)
      exit    <- startServer(config, telemetry, context)
    } yield exit

  private def startServer(
      config: ApiConfig,
      telemetry: Telemetry,
      context: LogContext
  ): IO[ExitCode] = {
    val logger = Log.instance[IO]("horizon.api.Main", context.current)
    for {
      migrated <- Migrations.run(config.db)
      _        <-
        logger.info(
          s"Database migrations ready (applied=${migrated.applied}, version=${migrated.schemaVersion.getOrElse("none")})"
        )
      limiter <- AdHocRateLimiter.instance(
                   config.adHocRateLimitPerMinute,
                   config.adHocRateLimitBurst
                 )
      bearerLimiter <- RateLimiter.instance[ByteVector](permitsPerMinute = 120, burst = 30)
      deviceLimiter <- DeviceLoginRoutes.RateLimiters.default
      requests      <- RequestTelemetry.instance(telemetry.meter)
      _             <- resources(config, telemetry, context, requests, logger).use { appResources =>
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
                 .zip(AdminRoutes.Assets.load)
                 .zip(ViewerRoutes.Assets.load)
                 .flatMap((mounted, admin, viewer) =>
                   serveHttp(config, appResources, mounted, admin, viewer, deviceLimiter)
                 )
             logger.info(s"Starting Horizon API server on 0.0.0.0:${config.httpPort}") *>
               logger.info(
                 if config.gheWebhookSecret.isDefined then
                   "GHE webhook enabled on POST /webhooks/ghe"
                 else
                   "GHE webhook disabled (HORIZON_GHE_WEBHOOK_SECRET is unset): a repository's visibility changes only when it uploads"
               ) *>
               logger.info(
                 config.syncApps.fold(
                   "No GHE Apps (HORIZON_GHE_SYNC_APP_ID is unset): no repository uploads for another"
                 )(apps =>
                   s"Sync repositories enabled (sync App ${apps.sync.appId}, reader App ${apps.reader.appId})"
                 )
               ) *>
               Bridge.toIO(server)
           }
    } yield ExitCode.Success
  }

  /** Every query a shipped client sends by hash: the editor's (ADR 0010), the agent's (ADR
    * 0011), the browser extension's (ADR 0035) and the admin panel's (ADR 0041). End-to-end
    * suites mount exactly this, so a query left out fails them. One query may be several
    * clients' (`Viewer`), so it is listed once.
    */
  val RegisteredQueries: List[PersistedQuery] =
    (LspQueries.all ++ McpQueries.all ++ BrowserQueries.all ++ AdminQueries.all).distinct

  /** [[RegisteredQueries]] as the persisted-query store takes them: hash → text. */
  val PersistedQueries: Map[String, String] = PersistedQuery.byHash(RegisteredQueries)

  private def serveHttp(
      config: ApiConfig,
      appResources: AppResources,
      mounted: GraphQLRoutes.Mounted,
      admin: AdminRoutes.Assets,
      viewer: ViewerRoutes.Assets,
      deviceLimiter: DeviceLoginRoutes.RateLimiters
  ): Task[Unit] = {
    given Network[Task] = Network.forAsync[Task]
    // Without a secret there is nothing to check a delivery against, so no endpoint.
    val webhook = config.gheWebhookSecret.fold(HttpRoutes.empty[Task])(
      GheWebhookRoutes.routes(appResources, _)
    )
    val rootRoutes = HomeRoutes.routes <+>
      AdminRoutes.routes(admin, appResources) <+>
      ViewerRoutes.routes(viewer, appResources) <+>
      PersistedQueryRoutes.routes(RegisteredQueries) <+>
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
    val logger = Log.instance[Task]("horizon.api.Main", ZIO.logAnnotations)
    val logged = ErrorAction.log(
      routes.orNotFound,
      messageFailureLogAction = (t, msg) => logger.debug(s"$msg: $t"),
      serviceErrorLogAction = (t, msg) => logger.error(msg, t)
    )
    // Outermost, so the request's line, span and id cover CORS and error handling too.
    val httpApp =
      appResources.requests.wrap(CorsPolicy.wrap(logged, config.corsAllowedOrigins))(using
        appResources.runner
      )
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

  private def resources(
      config: ApiConfig,
      telemetry: Telemetry,
      context: LogContext,
      requests: RequestTelemetry,
      logger: Log[IO]
  ): Resource[IO, AppResources] =
    for {
      (pool, objects, client) <- bundled(config, telemetry)
      jwks                    <- Resource.eval(
                JwksSource.instance(client, config.gheActionsOidc.jwksUri, 10.minutes)
              )
      grants <- Resource.eval(
                  RepoGrants.instance(
                    GheRepositories.instance(client, config.gheOAuth.apiBase),
                    (user, failure) =>
                      logger.warn(
                        s"GHE repository grants for user ${user.value} failed; denying private repositories",
                        failure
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
                          logger.warn(
                            "Reloading the session cipher keys failed; keeping the keys in hand",
                            failure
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
      Bridge.Runner(dispatcher, context, telemetry.tracer),
      requests,
      config.adminLogins,
      Links.of(config.gheOAuth.host, config.gheOAuth.redirectUri)
    )

  private def bundled(config: ApiConfig, telemetry: Telemetry): Resource[IO, Resources] =
    for {
      pool    <- Sessions.pooled(config.db, telemetry.tracer, telemetry.meter)
      objects <- S3ObjectStore.instance(config.s3)
      // github.com's OAuth token response carries more than Ember's default 4 KiB of
      // headers (CSP and friends); at the default, every login failed at the code exchange.
      client <- EmberClientBuilder
                  .default[IO]
                  .withMaxResponseHeaderSize(MaxResponseHeaderBytes)
                  .build
    } yield (pool, objects, client)
}
