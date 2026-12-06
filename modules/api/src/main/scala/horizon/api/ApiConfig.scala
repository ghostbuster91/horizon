package horizon.api

import cats.syntax.all.*
import ciris.*
import org.http4s.Uri
import org.http4s.headers.Origin
import scodec.bits.ByteVector

import horizon.api.http.CorsPolicy
import horizon.auth.{
  GheActionsOidcConfig,
  GheAppConfig,
  GheOAuthConfig,
  GheWebhook,
  SessionCipherConfig,
  SyncApps
}
import horizon.db.DbConfig
import horizon.objects.S3Config

/** Everything the `api` role (spec §4's other half of "one binary, two roles") needs to
  * start, read from the environment the same way [[horizon.ingest.WorkerConfig]] is.
  */
final case class ApiConfig(
    db: DbConfig,
    s3: S3Config,
    httpPort: Int,
    gheOAuth: GheOAuthConfig,
    gheActionsOidc: GheActionsOidcConfig,
    sessionCipher: SessionCipherConfig,
    corsAllowedOrigins: Set[Origin.Host],
    adHocRateLimitPerMinute: Int,
    adHocRateLimitBurst: Int,
    insecureCookies: Boolean,
    /** The secret GHE signs its webhook deliveries with (ADR 0021). Without one the
      * webhook endpoint does not exist.
      */
    gheWebhookSecret: Option[ByteVector],
    /** Horizon's own two GHE Apps (ADR 0029). Without them no repository uploads for
      * another.
      */
    syncApps: Option[SyncApps],
    /** `HORIZON_ADMIN_LOGINS`: the GHE logins that may approve libraries for indexing
      * (ADR 0037), comma-separated. Lower-cased here, as GHE compares logins.
      */
    adminLogins: Set[String]
)

object ApiConfig {

  /** `ciris`'s `map` turns an exception thrown while transforming a loaded value into a
    * config error naming the key — which is why parsing a `Uri` unsafely here is the
    * right amount of ceremony, not a shortcut around error handling.
    */
  private def uri(value: String): Uri = Uri.unsafeFromString(value)

  // HORIZON_GHE_API_BASE defaults to self-hosted GHE's `<host>/api/v3`; github.com needs
  // it set to `https://api.github.com`, since it serves the API off a different host.
  private def gheHostAndApiBase: ConfigValue[Effect, (Uri, Uri)] =
    (
      env("HORIZON_GHE_HOST").map(uri),
      env("HORIZON_GHE_API_BASE").map(uri).option
    ).parMapN((host, apiBase) => (host, apiBase.getOrElse(GheOAuthConfig.selfHostedApiBase(host))))

  private def gheOAuthConfig: ConfigValue[Effect, GheOAuthConfig] =
    (
      gheHostAndApiBase,
      env("HORIZON_GHE_OAUTH_CLIENT_ID"),
      env("HORIZON_GHE_OAUTH_CLIENT_SECRET").secret.map(_.value),
      env("HORIZON_GHE_OAUTH_REDIRECT_URI").map(uri),
      env("HORIZON_GHE_OAUTH_SCOPES").default("read:user,read:org,repo").map(_.split(',').toList)
    ).parMapN { case ((host, apiBase), clientId, clientSecret, redirectUri, scopes) =>
      GheOAuthConfig(host, apiBase, clientId, clientSecret, redirectUri, scopes)
    }

  private def gheActionsOidcConfig: ConfigValue[Effect, GheActionsOidcConfig] =
    (
      env("HORIZON_GHE_OIDC_ISSUER"),
      env("HORIZON_GHE_OIDC_AUDIENCE").default("horizon"),
      env("HORIZON_GHE_OIDC_JWKS_URI").map(uri)
    ).parMapN(GheActionsOidcConfig.apply)

  private def gheWebhookSecret: ConfigValue[Effect, Option[ByteVector]] =
    env("HORIZON_GHE_WEBHOOK_SECRET").secret.option.flatMap {
      case Some(secret) if secret.value.trim.isEmpty =>
        ConfigValue.failed(ConfigError("HORIZON_GHE_WEBHOOK_SECRET must not be blank"))
      case other => ConfigValue.default(other.map(secret => GheWebhook.secret(secret.value)))
    }

  /** One of Horizon's Apps (ADR 0029): its id and key, both or neither. */
  private def gheApp(prefix: String): ConfigValue[Effect, Option[GheAppConfig]] =
    (
      env(s"${prefix}_ID").option,
      env(s"${prefix}_PRIVATE_KEY").secret.option
    ).parTupled.flatMap {
      case (None, None)          => ConfigValue.default(None)
      case (Some(id), Some(key)) =>
        GheAppConfig.fromPem(id.trim, key.value) match {
          case Right(app)  => ConfigValue.default(Some(app))
          case Left(error) => ConfigValue.failed(ConfigError(s"${prefix}_PRIVATE_KEY: $error"))
        }
      case _ =>
        ConfigValue.failed(
          ConfigError(s"${prefix}_ID and ${prefix}_PRIVATE_KEY are set together or not at all")
        )
    }

  /** Both Apps or neither, and two different Apps: one App has one installation per
    * organization, and the two need different ones. Half of it is a mistake to stop at,
    * not a reason to run without sync repositories.
    */
  private def syncApps: ConfigValue[Effect, Option[SyncApps]] =
    (gheApp("HORIZON_GHE_SYNC_APP"), gheApp("HORIZON_GHE_READER_APP")).parTupled.flatMap {
      case (None, None)                                             => ConfigValue.default(None)
      case (Some(sync), Some(reader)) if sync.appId == reader.appId =>
        ConfigValue.failed(
          ConfigError(
            "HORIZON_GHE_SYNC_APP_ID and HORIZON_GHE_READER_APP_ID must be two different Apps"
          )
        )
      case (Some(sync), Some(reader)) => ConfigValue.default(Some(SyncApps(sync, reader)))
      case _                          =>
        ConfigValue.failed(
          ConfigError(
            "sync repositories need both HORIZON_GHE_SYNC_APP_* and HORIZON_GHE_READER_APP_*"
          )
        )
    }

  private def positiveInt(name: String, defaultValue: Int): ConfigValue[Effect, Int] =
    env(name)
      .as[Int]
      .default(defaultValue)
      .flatMap(value =>
        if value > 0 then ConfigValue.default(value)
        else ConfigValue.failed(ConfigError(s"$name must be > 0, got $value"))
      )

  private def corsAllowedOrigins: ConfigValue[Effect, Set[Origin.Host]] =
    env("HORIZON_CORS_ALLOWED_ORIGINS").option.flatMap {
      case None      => ConfigValue.default(Set.empty)
      case Some(raw) =>
        val entries = raw.split(',').map(_.trim).filter(_.nonEmpty).toList
        entries.traverse(CorsPolicy.parseOriginHost) match {
          case Right(hosts) => ConfigValue.default(hosts.toSet)
          case Left(error)  => ConfigValue.failed(ConfigError(error))
        }
    }

  def fromEnv: ConfigValue[Effect, ApiConfig] =
    (
      // Many short queries, not ingest's handful of long transactions (`DbConfig`'s own
      // comment on this field) — the api role wants a wider pool.
      DbConfig.fromEnv(defaultMaxSessions = 20),
      S3Config.fromEnv,
      env("HORIZON_HTTP_PORT")
        .as[Int]
        .default(8080)
        .flatMap(port =>
          if port > 0 && port <= 65535 then ConfigValue.default(port)
          else
            ConfigValue.failed(
              ConfigError(s"HORIZON_HTTP_PORT must be between 1 and 65535, got $port")
            )
        ),
      gheOAuthConfig,
      gheActionsOidcConfig,
      SessionCipherConfig.fromEnv,
      corsAllowedOrigins,
      positiveInt("HORIZON_ADHOC_RATE_LIMIT_PER_MINUTE", AdHocRateLimiter.DefaultPermitsPerMinute),
      positiveInt("HORIZON_ADHOC_RATE_LIMIT_BURST", AdHocRateLimiter.DefaultBurst),
      env("HORIZON_INSECURE_COOKIES").as[Boolean].default(false),
      gheWebhookSecret,
      syncApps,
      env("HORIZON_ADMIN_LOGINS")
        .default("")
        .map(_.split(',').map(_.trim.toLowerCase).filter(_.nonEmpty).toSet)
    ).parMapN(ApiConfig.apply)
}
