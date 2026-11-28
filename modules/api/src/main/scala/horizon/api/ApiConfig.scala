package horizon.api

import java.net.URI

import cats.syntax.all.*
import ciris.*
import fs2.io.file.Path
import org.http4s.Uri
import scodec.bits.ByteVector

import horizon.auth.{GheActionsOidcConfig, GheOAuthConfig}
import horizon.db.DbConfig
import horizon.objects.{S3Config, S3Credentials}

/** Everything the `api` role (spec §4's other half of "one binary, two roles") needs to
  * start, read from the environment the same way [[horizon.ingest.WorkerConfig]] is.
  */
final case class ApiConfig(
    db: DbConfig,
    s3: S3Config,
    mirrorRoot: Path,
    httpPort: Int,
    gheOAuth: GheOAuthConfig,
    gheActionsOidc: GheActionsOidcConfig,
    sessionCipherKey: ByteVector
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
      env("HORIZON_DB_PASSWORD").option,
      // Many short queries, not ingest's handful of long transactions (`DbConfig`'s own
      // comment on this field) — the api role wants a wider pool.
      env("HORIZON_DB_MAX_SESSIONS").as[Int].default(20)
    ).parMapN(DbConfig.apply)

  private def credentials: ConfigValue[Effect, Option[S3Credentials]] =
    (env("HORIZON_S3_ACCESS_KEY_ID").option, env("HORIZON_S3_SECRET_ACCESS_KEY").option)
      .parMapN((accessKeyId, secretAccessKey) =>
        (accessKeyId, secretAccessKey).mapN(S3Credentials.apply)
      )

  private def s3Config: ConfigValue[Effect, S3Config] =
    (
      env("HORIZON_S3_BUCKET"),
      env("HORIZON_S3_REGION").default("garage"),
      env("HORIZON_S3_ENDPOINT").map(URI.create).option,
      credentials,
      env("HORIZON_S3_PATH_STYLE").as[Boolean].default(true),
      env("HORIZON_S3_RAW_UPLOAD_RETENTION_DAYS").as[Int].default(30)
    ).parMapN(S3Config.apply)

  private def gheOAuthConfig: ConfigValue[Effect, GheOAuthConfig] =
    (
      env("HORIZON_GHE_HOST").map(uri),
      env("HORIZON_GHE_OAUTH_CLIENT_ID"),
      env("HORIZON_GHE_OAUTH_CLIENT_SECRET"),
      env("HORIZON_GHE_OAUTH_REDIRECT_URI").map(uri),
      env("HORIZON_GHE_OAUTH_SCOPES").default("read:user,read:org,repo").map(_.split(',').toList)
    ).parMapN(GheOAuthConfig.apply)

  private def gheActionsOidcConfig: ConfigValue[Effect, GheActionsOidcConfig] =
    (
      env("HORIZON_GHE_OIDC_ISSUER"),
      env("HORIZON_GHE_OIDC_AUDIENCE").default("horizon"),
      env("HORIZON_GHE_OIDC_JWKS_URI").map(uri)
    ).parMapN(GheActionsOidcConfig.apply)

  private def sessionCipherKey: ConfigValue[Effect, ByteVector] =
    env("HORIZON_SESSION_CIPHER_KEY").map(value =>
      ByteVector.fromBase64(value).getOrElse(throw IllegalArgumentException("not valid base64"))
    )

  def fromEnv: ConfigValue[Effect, ApiConfig] =
    (
      dbConfig,
      s3Config,
      env("HORIZON_GIT_MIRROR_ROOT").map(Path(_)),
      env("HORIZON_HTTP_PORT").as[Int].default(8080),
      gheOAuthConfig,
      gheActionsOidcConfig,
      sessionCipherKey
    ).parMapN(ApiConfig.apply)
}
