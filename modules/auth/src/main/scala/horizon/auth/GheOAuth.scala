package horizon.auth

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.headers.{Accept, Authorization}
import org.http4s.{AuthScheme, Credentials, Headers, MediaType, Method, Request, Uri}

/** Where to find GHE's OAuth endpoints and how to identify as this application (spec §5:
  * "OAuth 2.0 authorization code + PKCE against the GHE instance").
  *
  * `host` serves the OAuth flow (`/login/oauth/...`); `apiBase` serves the REST API. They
  * are separate because the two deployments disagree on where the API lives: self-hosted
  * GHE serves it off the same host under `/api/v3` ([[GheOAuthConfig.selfHostedApiBase]]),
  * while github.com splits it out onto `https://api.github.com`, with no path prefix.
  */
final case class GheOAuthConfig(
    host: Uri,
    apiBase: Uri,
    clientId: String,
    clientSecret: String,
    redirectUri: Uri,
    /** Spec §5: `read:user`, `read:org`, `repo`. */
    scopes: List[String]
) {
  def authorizeEndpoint: Uri = host / "login" / "oauth" / "authorize"
  def tokenEndpoint: Uri     = host / "login" / "oauth" / "access_token"
  def userEndpoint: Uri      = apiBase / "user"

  /** RFC 8628's device authorization endpoint, which GHE and github.com both serve off the
    * OAuth host. Answers only if the OAuth app has "Enable Device Flow" ticked.
    */
  def deviceCodeEndpoint: Uri = host / "login" / "device" / "code"
}

object GheOAuthConfig {

  /** Where a self-hosted GHE instance at `host` serves its REST API. */
  def selfHostedApiBase(host: Uri): Uri = host / "api" / "v3"
}

final case class GheTokenResponse(accessToken: String, tokenType: String, scope: String)

final case class GheViewer(id: Long, login: String)

/** Why [[GheOAuth.exchangeCode]] can fail even on an HTTP 200: GHE's OAuth token endpoint
  * reports a rejected code or verifier as a 200 response whose JSON body is `{"error":
  * ..., "error_description": ...}` rather than as a non-2xx status — a classic-OAuth
  * quirk this module has to decode around rather than rely on the status code for.
  */
enum GheOAuthError {
  case Rejected(error: String, description: Option[String])
  case MalformedResponse(detail: String)
}

/** The two GHE calls spec §5's human login makes beyond building the redirect URL itself:
  * trading an authorization code (plus the PKCE verifier) for an access token, and
  * identifying who that token belongs to. Polymorphic in `F[_]` only so a test can swap
  * in a stub [[org.http4s.client.Client]] — there is one real implementation and no
  * second effect system in prospect, same reasoning as the rest of this codebase's
  * `F[_]`-on-traits seam.
  */
trait GheOAuth[F[_]] {

  /** Pure: no network call, just the URL a login link points the browser at. `challenge`
    * is PKCE's `code_challenge` ([[Pkce.challengeFor]]); `state` is the same value
    * `LoginFlow` stored the verifier under, so the callback can find it again.
    */
  def authorizeUrl(state: String, challenge: String): Uri

  def exchangeCode(code: String, verifier: String): F[Either[GheOAuthError, GheTokenResponse]]

  def fetchViewer(accessToken: String): F[GheViewer]
}

object GheOAuth {

  def instance(client: Client[IO], config: GheOAuthConfig): GheOAuth[IO] =
    new GheOAuth[IO] {

      def authorizeUrl(state: String, challenge: String): Uri =
        config.authorizeEndpoint
          .withQueryParam("client_id", config.clientId)
          .withQueryParam("redirect_uri", config.redirectUri.renderString)
          .withQueryParam("scope", config.scopes.mkString(" "))
          .withQueryParam("state", state)
          .withQueryParam("code_challenge", challenge)
          .withQueryParam("code_challenge_method", "S256")

      def exchangeCode(
          code: String,
          verifier: String
      ): IO[Either[GheOAuthError, GheTokenResponse]] = {
        val body = Json.obj(
          "client_id"     -> config.clientId.asJson,
          "client_secret" -> config.clientSecret.asJson,
          "code"          -> code.asJson,
          "redirect_uri"  -> config.redirectUri.renderString.asJson,
          "code_verifier" -> verifier.asJson
        )
        val request = Request[IO](Method.POST, config.tokenEndpoint)
          .withHeaders(Headers(Accept(MediaType.application.json)))
          .withEntity(body)
        client.expect[Json](request).map(decodeTokenResponse)
      }

      def fetchViewer(accessToken: String): IO[GheViewer] = {
        val request = Request[IO](Method.GET, config.userEndpoint).withHeaders(
          Headers(Authorization(Credentials.Token(AuthScheme.Bearer, accessToken)))
        )
        client
          .expect[Json](request)
          .flatMap(json =>
            IO.fromEither(
              json
                .as[GheViewer](using viewerDecoder)
                .leftMap(failure =>
                  IllegalStateException(s"GHE /user response: ${failure.message}")
                )
            )
          )
      }
    }

  private val tokenResponseDecoder: io.circe.Decoder[GheTokenResponse] =
    io.circe.Decoder.forProduct3("access_token", "token_type", "scope")(GheTokenResponse.apply)

  private val oauthErrorDecoder: io.circe.Decoder[(String, Option[String])] =
    io.circe.Decoder.forProduct2("error", "error_description")((e: String, d: Option[String]) =>
      (e, d)
    )

  private val viewerDecoder: io.circe.Decoder[GheViewer] =
    io.circe.Decoder.forProduct2("id", "login")(GheViewer.apply)

  private def decodeTokenResponse(json: Json): Either[GheOAuthError, GheTokenResponse] =
    json
      .as[GheTokenResponse](using tokenResponseDecoder)
      .leftMap(_ =>
        json
          .as[(String, Option[String])](using oauthErrorDecoder)
          .fold(
            failure => GheOAuthError.MalformedResponse(failure.message),
            { case (error, description) => GheOAuthError.Rejected(error, description) }
          )
      )
}
