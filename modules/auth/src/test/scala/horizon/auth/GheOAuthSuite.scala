package horizon.auth

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.headers.Authorization
import org.http4s.{HttpApp, Response, Status, Uri}
import weaver.SimpleIOSuite

/** The two GHE calls spec §5's login makes, stubbed at the HTTP layer with
  * `Client.fromHttpApp` — this is a wire-format/parsing test, not a test of GHE's own API
  * (unlike, say, the object-store tests against a real Garage), so a canned response is
  * the right level of mock rather than a liability.
  */
object GheOAuthSuite extends SimpleIOSuite {

  private val config = GheOAuthConfig(
    host = Uri.unsafeFromString("https://ghe.example.com"),
    apiBase = Uri.unsafeFromString("https://ghe.example.com/api/v3"),
    clientId = "client-123",
    clientSecret = "secret-xyz",
    redirectUri = Uri.unsafeFromString("https://horizon.example.com/callback"),
    scopes = List("read:user", "read:org", "repo")
  )

  private def clientReturning(json: Json): Client[IO] =
    Client.fromHttpApp(HttpApp[IO](_ => IO.pure(Response[IO](Status.Ok).withEntity(json))))

  pureTest("authorizeUrl carries the PKCE challenge, state and redirect, never the verifier") {
    val oauth = GheOAuth.instance(Client.fromHttpApp(HttpApp.notFound[IO]), config)
    val url   = oauth.authorizeUrl("state-abc", "challenge-xyz").renderString
    expect.all(
      url.startsWith("https://ghe.example.com/login/oauth/authorize"),
      url.contains("client_id=client-123"),
      url.contains("state=state-abc"),
      url.contains("code_challenge=challenge-xyz"),
      url.contains("code_challenge_method=S256"),
      !url.contains("verifier")
    )
  }

  test("a successful code exchange decodes the token response") {
    val json =
      Json.obj(
        "access_token" -> "ghu_abc".asJson,
        "token_type"   -> "bearer".asJson,
        "scope"        -> "repo,read:org".asJson
      )
    GheOAuth.instance(clientReturning(json), config).exchangeCode("code", "verifier").map { result =>
      expect.same(Right(GheTokenResponse("ghu_abc", "bearer", "repo,read:org")), result)
    }
  }

  test("GHE's 200-with-error-body quirk decodes as a rejection, not a parse failure") {
    val json = Json.obj(
      "error"             -> "bad_verification_code".asJson,
      "error_description" -> "The code passed is incorrect or expired.".asJson
    )
    GheOAuth.instance(clientReturning(json), config).exchangeCode("code", "verifier").map { result =>
      expect.same(
        Left(
          GheOAuthError
            .Rejected("bad_verification_code", Some("The code passed is incorrect or expired."))
        ),
        result
      )
    }
  }

  test("a response that is neither a token nor a recognizable error is reported as malformed") {
    GheOAuth.instance(clientReturning(Json.obj()), config).exchangeCode("code", "verifier").map {
      result =>
        expect(result.left.exists(_.isInstanceOf[GheOAuthError.MalformedResponse]))
    }
  }

  test("fetchViewer decodes id and login from the /user response") {
    val json = Json.obj("id" -> 42L.asJson, "login" -> "octocat".asJson)
    GheOAuth.instance(clientReturning(json), config).fetchViewer("a-token").map { viewer =>
      expect.same(GheViewer(42L, "octocat"), viewer)
    }
  }

  test("fetchViewer sends the access token as a bearer credential") {
    val app = HttpApp[IO] { req =>
      val authorized =
        req.headers.get[Authorization].exists(_.credentials.toString.contains("my-secret-token"))
      IO.pure {
        if authorized then
          Response[IO](Status.Ok).withEntity(Json.obj("id" -> 1L.asJson, "login" -> "x".asJson))
        else Response[IO](Status.Unauthorized)
      }
    }
    GheOAuth.instance(Client.fromHttpApp(app), config).fetchViewer("my-secret-token").map { viewer =>
      expect.same("x", viewer.login)
    }
  }

  test("github.com splits OAuth and the API across hosts: /user goes to apiBase, not host") {
    val dotCom = config.copy(
      host = Uri.unsafeFromString("https://github.com"),
      apiBase = Uri.unsafeFromString("https://api.github.com")
    )
    val app = HttpApp[IO] { req =>
      IO.pure {
        if req.uri.renderString == "https://api.github.com/user" then
          Response[IO](Status.Ok).withEntity(Json.obj("id" -> 7L.asJson, "login" -> "dc".asJson))
        else Response[IO](Status.NotFound)
      }
    }
    val oauth = GheOAuth.instance(Client.fromHttpApp(app), dotCom)
    oauth.fetchViewer("t").map { viewer =>
      expect.all(
        viewer.login == "dc",
        oauth
          .authorizeUrl("s", "c")
          .renderString
          .startsWith("https://github.com/login/oauth/authorize")
      )
    }
  }

  pureTest("self-hosted GHE serves its API under /api/v3 on the same host") {
    expect.same(
      "https://ghe.example.com/api/v3/user",
      config.copy(apiBase = GheOAuthConfig.selfHostedApiBase(config.host)).userEndpoint.renderString
    )
  }
}
