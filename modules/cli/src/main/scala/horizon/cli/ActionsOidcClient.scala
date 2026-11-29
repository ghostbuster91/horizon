package horizon.cli

import cats.effect.IO
import io.circe.Decoder
import org.http4s.circe.*
import org.http4s.client.Client
import org.http4s.headers.{Accept, Authorization}
import org.http4s.{AuthScheme, Credentials, Headers, MediaType, Method, Request, Uri}

/** Acquires a short-lived OIDC JWT from a GitHub / GHE Actions runner (spec §5).
  *
  * Actions exposes `ACTIONS_ID_TOKEN_REQUEST_URL` and `ACTIONS_ID_TOKEN_REQUEST_TOKEN` in
  * jobs with `permissions: id-token: write`. Calling that endpoint with
  * `audience=<horizon>` yields the signed JWT that Horizon's `GheActionsOidc` validates
  * against GHE's JWKS.
  */
trait ActionsOidcClient[F[_]] {
  def fetchToken(requestUrl: Uri, requestToken: String, audience: String): F[String]
}

object ActionsOidcClient {

  private final case class TokenResponse(value: String)

  private given Decoder[TokenResponse] = Decoder.forProduct1("value")(TokenResponse.apply)

  def instance(client: Client[IO]): ActionsOidcClient[IO] =
    new Instance(client)

  private final class Instance(client: Client[IO]) extends ActionsOidcClient[IO] {

    override def fetchToken(requestUrl: Uri, requestToken: String, audience: String): IO[String] = {
      val uri     = requestUrl.withQueryParam("audience", audience)
      val request = Request[IO](
        method = Method.GET,
        uri = uri,
        headers = Headers(
          Authorization(Credentials.Token(AuthScheme.Bearer, requestToken)),
          Accept(MediaType.application.json)
        )
      )
      client.run(request).use { response =>
        if response.status.isSuccess then response.asJsonDecode[TokenResponse].map(_.value)
        else
          response.bodyText.compile.string.flatMap { body =>
            IO.raiseError(
              CliException(
                s"Actions OIDC token request failed (${response.status.code}): ${body.take(300)}"
              )
            )
          }
      }
    }
  }
}

final case class CliException(message: String) extends RuntimeException(message, null, false, false)
