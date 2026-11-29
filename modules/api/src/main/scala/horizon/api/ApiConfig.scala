package horizon.api

import java.net.URI

import cats.syntax.all.*
import ciris.*
import fs2.io.file.Path
import org.http4s.Uri
import org.http4s.headers.Origin
import scodec.bits.ByteVector

import horizon.api.http.CorsPolicy
import horizon.auth.{GheActionsOidcConfig, GheOAuthConfig}
import horizon.db.DbConfig
import horizon.git.GitCredentials
import horizon.objects.{S3Config, S3Credentials}

/** Everything the `api` role (spec §4's other half of "one binary, two roles") needs to
  * start, read from the environment the same way [[horizon.ingest.WorkerConfig]] is.
  */
final case class ApiConfig(
    db: DbConfig,
    s3: S3Config,
    mirrorRoot: Path,
    gitCredentials: Option[GitCredentials],
    httpPort: Int,
    gheOAuth: GheOAuthConfig,
    gheActionsOidc: GheActionsOidcConfig,
    sessionCipherKey: ByteVector,
    corsAllowedOrigins: Set[Origin.Host],
    adHocRateLimitPerMinute: Int,
    adHocRateLimitBurst: Int,
    insecureCookies: Boolean
)

object ApiConfig {

  /** `ciris`'s `map` turns an exception thrown while transforming a loaded value into a
    * config error naming the key — which is why parsing a `Uri` unsafely here is the
    * right amount of ceremony, not a shortcut around error handling.
    */
  private def uri(value: String): Uri = Uri.unsafeFromString(value)

  private def dbConfig: ConfigValue[Effect, DbConfig] =
    (
      env("HORIZON_DB_HOST").default("localhost"),
      env("HORIZON_DB_PORT").as[Int].default(5432),
      env("HORIZON_DB_NAME").default("horizon"),
      env("HORIZON_DB_USER").default("horizon"),
      // `.secret` redacts the password from any error ciris reports while loading or
      // decoding this value — unwrapped immediately after since `DbConfig.password`'s
      // own type (owned by `modules/db`) isn't part of this change.
      env("HORIZON_DB_PASSWORD").secret.option.map(_.map(_.value)),
      // Many short queries, not ingest's handful of long transactions (`DbConfig`'s own
      // comment on this field) — the api role wants a wider pool.
      env("HORIZON_DB_MAX_SESSIONS").as[Int].default(20)
    ).parMapN(DbConfig.apply)

  /** `(Option, Option).mapN` on `Option` itself only ever combines two `Some`s — one key
    * set without the other silently collapses to `None` ("no credentials configured")
    * instead of the half-configured pair it actually is, which would make Horizon start
    * up access-denied against S3 rather than failing fast at config load.
    */
  private def credentials: ConfigValue[Effect, Option[S3Credentials]] =
    (
      env("HORIZON_S3_ACCESS_KEY_ID").option,
      env("HORIZON_S3_SECRET_ACCESS_KEY").secret.option
    ).parTupled
      .flatMap {
        case (Some(accessKeyId), Some(secretAccessKey)) =>
          ConfigValue.default(Some(S3Credentials(accessKeyId, secretAccessKey.value)))
        case (None, None)    => ConfigValue.default(None)
        case (Some(_), None) =>
          ConfigValue.failed(
            ConfigError(
              "HORIZON_S3_SECRET_ACCESS_KEY must be set when HORIZON_S3_ACCESS_KEY_ID is"
            )
          )
        case (None, Some(_)) =>
          ConfigValue.failed(
            ConfigError(
              "HORIZON_S3_ACCESS_KEY_ID must be set when HORIZON_S3_SECRET_ACCESS_KEY is"
            )
          )
      }

  private def s3Config: ConfigValue[Effect, S3Config] =
    (
      env("HORIZON_S3_BUCKET"),
      env("HORIZON_S3_REGION").default("garage"),
      env("HORIZON_S3_ENDPOINT").map(URI.create).option,
      credentials,
      env("HORIZON_S3_PATH_STYLE").as[Boolean].default(true),
      env("HORIZON_S3_RAW_UPLOAD_RETENTION_DAYS").as[Int].default(30)
    ).parMapN(S3Config.apply)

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

  private def sessionCipherKey: ConfigValue[Effect, ByteVector] =
    env("HORIZON_SESSION_CIPHER_KEY").secret
      .map(_.value)
      .map(value =>
        ByteVector.fromBase64(value).getOrElse(throw IllegalArgumentException("not valid base64"))
      )

  private def gitCredentials: ConfigValue[Effect, Option[GitCredentials]] =
    (
      env("HORIZON_GIT_USERNAME").default("x-access-token"),
      env("HORIZON_GIT_TOKEN").secret.option
    ).parMapN((username, token) => token.map(secret => GitCredentials(username, secret.value)))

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
      dbConfig,
      s3Config,
      env("HORIZON_GIT_MIRROR_ROOT").map(Path(_)),
      gitCredentials,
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
      sessionCipherKey,
      corsAllowedOrigins,
      positiveInt("HORIZON_ADHOC_RATE_LIMIT_PER_MINUTE", AdHocRateLimiter.DefaultPermitsPerMinute),
      positiveInt("HORIZON_ADHOC_RATE_LIMIT_BURST", AdHocRateLimiter.DefaultBurst),
      env("HORIZON_INSECURE_COOKIES").as[Boolean].default(false)
    ).parMapN(ApiConfig.apply)
}
