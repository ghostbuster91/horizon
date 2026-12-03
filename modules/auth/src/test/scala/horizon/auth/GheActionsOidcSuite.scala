package horizon.auth

import java.time.Instant
import java.util.Date

import cats.effect.IO
import cats.syntax.all.*
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.{JWKSet, RSAKey}
import com.nimbusds.jose.{JWSAlgorithm, JWSHeader}
import com.nimbusds.jwt.{JWTClaimsSet, SignedJWT}
import org.http4s.Uri
import weaver.SimpleIOSuite

/** Spec §5's security-critical sentence, tested directly: "Horizon validates it against
  * the GHE OIDC JWKS and authorizes an upload for *exactly* the repository named in the
  * `repository` claim." Every rejection case here is a way a malicious or merely
  * misconfigured CI job could otherwise poison a repository it doesn't own.
  */
object GheActionsOidcSuite extends SimpleIOSuite {

  private val issuer       = "https://ghe.example.com/_services/token"
  private val audience     = "https://horizon.example.com"
  private val expectedRepo = "acme/widgets"

  // Same declared kid, different key material: a token "signed by a key not in the
  // JWKS" in practice means an attacker's key claiming our key's id, not a key with some
  // other id — that's the scenario worth failing on.
  private val signingKey: RSAKey    = RSAKeyGenerator(2048).keyID("test-kid").generate()
  private val impostorKey: RSAKey   = RSAKeyGenerator(2048).keyID("test-kid").generate()
  private val unknownKidKey: RSAKey = RSAKeyGenerator(2048).keyID("other-kid").generate()

  private val jwks = JWKSet(java.util.List.of(signingKey.toPublicJWK()))

  private val config =
    GheActionsOidcConfig(issuer, audience, Uri.unsafeFromString("https://ghe.example.com/jwks"))

  private def fixedJwks(set: JWKSet): JwksSource[IO] =
    new JwksSource[IO] {
      def current: IO[JWKSet]      = IO.pure(set)
      def forceRefresh: IO[JWKSet] = IO.pure(set)
    }

  private def token(
      key: RSAKey = signingKey,
      issuer: String = issuer,
      audience: String = audience,
      repository: Option[String] = Some(expectedRepo),
      repositoryVisibility: Option[String] = Some("private"),
      // A string of digits, which is how GHE writes it.
      repositoryId: Option[Object] = Some("74"),
      expiresAt: Instant = Instant.now().plusSeconds(300),
      notBefore: Option[Instant] = None
  ): String = {
    val builder = JWTClaimsSet
      .Builder()
      .issuer(issuer)
      .audience(audience)
      .subject("repo:acme/widgets:ref:refs/heads/main")
      .expirationTime(Date.from(expiresAt))
    notBefore.foreach(nbf => builder.notBeforeTime(Date.from(nbf)))
    repository.foreach(builder.claim("repository", _))
    repositoryVisibility.foreach(builder.claim("repository_visibility", _))
    repositoryId.foreach(builder.claim("repository_id", _))
    val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID).build()
    val signed = SignedJWT(header, builder.build())
    signed.sign(RSASSASigner(key))
    signed.serialize()
  }

  private def validate(jwt: String, repo: String = expectedRepo, keys: JWKSet = jwks) =
    GheActionsOidc.instance(fixedJwks(keys), config).validate(jwt, repo)

  test("a correctly signed token for the expected repository validates") {
    validate(token()).map(result => expect.same(Right(expectedRepo), result.map(_.repository)))
  }

  test("the repository's visibility is GHE's signed claim") {
    (
      validate(token(repositoryVisibility = Some("internal"))),
      validate(token(repositoryVisibility = Some("public")))
    ).tupled.map { (internal, public) =>
      expect.all(
        internal.map(_.repositoryVisibility) == Right(horizon.db.Visibility.Internal),
        public.map(_.repositoryVisibility) == Right(horizon.db.Visibility.Public)
      )
    }
  }

  test("a token without a repository_visibility claim is rejected, not taken as some default") {
    validate(token(repositoryVisibility = None)).map(result =>
      expect(result == Left(OidcError.MissingRepositoryVisibilityClaim))
    )
  }

  test("a repository_visibility Horizon does not know is rejected") {
    validate(token(repositoryVisibility = Some("secret"))).map(result =>
      expect(result == Left(OidcError.UnknownRepositoryVisibility("secret")))
    )
  }

  test("the repository's id is GHE's signed claim, a string of digits or a number") {
    (
      validate(token()),
      validate(token(repositoryId = Some(java.lang.Long.valueOf(1296269L))))
    ).tupled.map { (asString, asNumber) =>
      expect.all(
        asString.map(_.repositoryId) == Right(horizon.db.GheRepoId(74L)),
        asNumber.map(_.repositoryId) == Right(horizon.db.GheRepoId(1296269L))
      )
    }
  }

  test("a token without a usable repository_id claim is rejected") {
    (
      validate(token(repositoryId = None)),
      validate(token(repositoryId = Some("acme/widgets"))),
      validate(token(repositoryId = Some(java.lang.Boolean.TRUE)))
    ).tupled.map { (missing, notANumber, notAnId) =>
      expect.all(
        missing == Left(OidcError.MissingRepositoryIdClaim),
        notANumber == Left(OidcError.InvalidRepositoryId("acme/widgets")),
        notAnId == Left(OidcError.InvalidRepositoryId("true"))
      )
    }
  }

  test("a token naming a different repository is rejected, not silently resolved to ours") {
    validate(token(repository = Some("acme/other"))).map(result =>
      expect.same(Left(OidcError.RepositoryMismatch("acme/other", expectedRepo)), result)
    )
  }

  test("a token with no repository claim at all is rejected") {
    validate(token(repository = None)).map(result =>
      expect.same(Left(OidcError.MissingRepositoryClaim), result)
    )
  }

  test("a token signed by a different key claiming our key's id fails signature verification") {
    validate(token(key = impostorKey)).map(result =>
      expect.same(Left(OidcError.InvalidSignature), result)
    )
  }

  test("a token whose kid isn't in the JWKS at all is rejected without attempting any key") {
    validate(token(key = unknownKidKey)).map(result =>
      expect.same(Left(OidcError.UnknownSigningKey(Some("other-kid"))), result)
    )
  }

  test("a token naming the same repository with different casing validates") {
    validate(token(repository = Some("Acme/Widgets")), repo = "acme/widgets").map(result =>
      expect.same(Right("Acme/Widgets"), result.map(_.repository))
    )
  }

  test("notBefore tolerates small NTP clock skew and rejects far-future tokens") {
    val now = Instant.now()
    (
      validate(token(notBefore = Some(now.plusSeconds(10)))),
      validate(token(notBefore = Some(now.plusSeconds(60))))
    ).tupled.map { (withinSkew, tooEarly) =>
      expect(withinSkew.isRight) and expect.same(Left(OidcError.NotYetValid), tooEarly)
    }
  }

  test("an expired token is rejected") {
    validate(token(expiresAt = Instant.now().minusSeconds(60))).map(result =>
      expect.same(Left(OidcError.Expired), result)
    )
  }

  test("a token from the wrong issuer is rejected") {
    validate(token(issuer = "https://not-our-ghe.example.com/_services/token")).map(result =>
      expect(result.isLeft && result.left.exists(_.isInstanceOf[OidcError.WrongIssuer]))
    )
  }

  test("a token for the wrong audience is rejected") {
    validate(token(audience = "https://someone-elses-horizon.example.com")).map(result =>
      expect(result.isLeft && result.left.exists(_.isInstanceOf[OidcError.WrongAudience]))
    )
  }

  test("a string that isn't a JWT at all is rejected as malformed rather than thrown") {
    validate("this-is-not-a-jwt").map(result =>
      expect(result.isLeft && result.left.exists(_.isInstanceOf[OidcError.Malformed]))
    )
  }
}
