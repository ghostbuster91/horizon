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
  private val commit       = "3f2a9c1e5b7d4e8a9c217d4e5f6a8b90c1d2e3f4"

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
      sha: Option[String] = Some(commit),
      ref: Option[String] = Some("refs/heads/main"),
      // The string "true" or "false", which is how GHE writes it.
      refProtected: Option[Object] = Some("false"),
      eventName: Option[String] = Some("push"),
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
    sha.foreach(builder.claim("sha", _))
    ref.foreach(builder.claim("ref", _))
    refProtected.foreach(builder.claim("ref_protected", _))
    eventName.foreach(builder.claim("event_name", _))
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

  test("the commit, the ref and its protection are GHE's signed claims") {
    (
      validate(token()),
      validate(token(ref = Some("refs/tags/v1.0.0"), refProtected = Some("true"))),
      validate(token(refProtected = Some(java.lang.Boolean.TRUE)))
    ).tupled.map { (branch, tag, asBoolean) =>
      expect.all(
        branch.map(c => (c.sha, c.ref, c.refProtected)) ==
          Right((commit, "refs/heads/main", false)),
        tag.map(c => (c.ref, c.refProtected)) == Right(("refs/tags/v1.0.0", true)),
        asBoolean.map(_.refProtected) == Right(true)
      )
    }
  }

  test("a token without a sha or a ref claim is rejected") {
    (
      validate(token(sha = None)),
      validate(token(sha = Some(""))),
      validate(token(ref = None))
    ).tupled.map { (noSha, emptySha, noRef) =>
      expect.all(
        noSha == Left(OidcError.MissingShaClaim),
        emptySha == Left(OidcError.MissingShaClaim),
        noRef == Left(OidcError.MissingRefClaim)
      )
    }
  }

  test("a ref_protected claim that is missing or unreadable is not protected") {
    (
      validate(token(refProtected = None)),
      validate(token(refProtected = Some("yes"))),
      validate(token(refProtected = Some(java.lang.Integer.valueOf(1))))
    ).tupled.map { (missing, word, number) =>
      expect.all(
        missing.map(_.refProtected) == Right(false),
        word.map(_.refProtected) == Right(false),
        number.map(_.refProtected) == Right(false)
      )
    }
  }

  test("a pull request's job is told from every other by its event, exactly") {
    (
      validate(token(eventName = Some("pull_request"))),
      validate(token()),
      // Runs for the base branch's commit, which its `sha` names: held to it like a push.
      validate(token(eventName = Some("pull_request_target"))),
      validate(token(eventName = None))
    ).tupled.map { (pullRequest, push, target, unnamed) =>
      expect.all(
        pullRequest.map(_.pullRequest) == Right(true),
        push.map(_.pullRequest) == Right(false),
        target.map(_.pullRequest) == Right(false),
        unnamed.map(_.pullRequest) == Right(false)
      )
    }
  }

  private def claims(
      ref: String = "refs/heads/main",
      refProtected: Boolean = false,
      pullRequest: Boolean = false
  ): OidcClaims =
    OidcClaims(
      repository = expectedRepo,
      subject = s"repo:$expectedRepo:ref:$ref",
      repositoryVisibility = horizon.db.Visibility.Private,
      repositoryId = horizon.db.GheRepoId(74L),
      sha = commit,
      ref = ref,
      refProtected = refProtected,
      event = Some(if pullRequest then "pull_request" else "push")
    )

  import horizon.db.SnapshotKind.{BranchHead, Release}

  pureTest("a token covers the upload of its own commit on its own ref") {
    expect.all(
      claims().covers(commit, "refs/heads/main", BranchHead) == Right(()),
      // Commit ids are hex: a client that upper-cases one names the same commit.
      claims().covers(commit.toUpperCase, "refs/heads/main", BranchHead) == Right(())
    )
  }

  pureTest("a token does not cover another commit, however close") {
    val other = commit.init + "5"
    expect.all(
      claims().covers(other, "refs/heads/main", BranchHead) ==
        Left(OidcBindingError.CommitMismatch(token = commit, upload = other)),
      claims().covers(commit.take(12), "refs/heads/main", BranchHead).isLeft
    )
  }

  pureTest("a token does not cover another ref, and refs compare exactly") {
    expect.all(
      claims(ref = "refs/heads/feature").covers(commit, "refs/heads/main", BranchHead) ==
        Left(
          OidcBindingError.RefMismatch(token = "refs/heads/feature", upload = "refs/heads/main")
        ),
      // git refs are case-sensitive, and a short name is not the ref.
      claims().covers(commit, "refs/heads/Main", BranchHead).isLeft,
      claims().covers(commit, "main", BranchHead).isLeft
    )
  }

  pureTest("a release needs no protected ref, only its own commit and ref") {
    val tag = "refs/tags/v1.0.0"
    expect.all(
      claims(ref = tag).covers(commit, tag, Release) == Right(()),
      claims(ref = tag, refProtected = true).covers(commit, tag, Release) == Right(()),
      claims().covers(commit, "refs/heads/main", Release) == Right(()),
      // A protected ref does not stand in for the right commit.
      claims(ref = tag, refProtected = true).covers(commit.init + "5", tag, Release).isLeft
    )
  }

  pureTest("a pull request's token covers any commit, on the pull request's own ref") {
    val pull = "refs/pull/7/merge"
    val head = commit.init + "5"
    expect.all(
      // The head commit a checkout has, which the token has no claim for.
      claims(ref = pull, pullRequest = true).covers(head, pull, BranchHead) == Right(()),
      // And the merge commit GHE started the job for.
      claims(ref = pull, pullRequest = true).covers(commit, pull, BranchHead) == Right(()),
      // Never under a branch's name, the pull request's own branch included.
      claims(ref = pull, pullRequest = true).covers(head, "refs/heads/main", BranchHead) ==
        Left(OidcBindingError.RefMismatch(token = pull, upload = "refs/heads/main")),
      claims(ref = pull, pullRequest = true).covers(head, "refs/heads/feature", BranchHead).isLeft
    )
  }

  pureTest("a pull request is not a release") {
    val pull = "refs/pull/7/merge"
    expect.all(
      claims(ref = pull, pullRequest = true).covers(commit, pull, Release) ==
        Left(OidcBindingError.PullRequestRelease(pull)),
      // Protection of the ref, if GHE ever claimed it, changes nothing.
      claims(ref = pull, refProtected = true, pullRequest = true)
        .covers(commit, pull, Release)
        .isLeft
    )
  }

  test("a token naming a different repository is rejected, not silently resolved to ours") {
    validate(token(repository = Some("acme/other"))).map(result =>
      expect.same(Left(OidcError.RepositoryMismatch("acme/other", expectedRepo)), result)
    )
  }

  test("verify checks everything but which repository a token is for (ADR 0029)") {
    val oidc = GheActionsOidc.instance(fixedJwks(jwks), config)
    (
      oidc.verify(token(repository = Some("acme/sync"), eventName = Some("schedule"))),
      oidc.verify(token(repository = Some("acme/sync"), key = impostorKey)),
      oidc.verify(token(repository = None))
    ).tupled.map { (other, forged, unnamed) =>
      expect.all(
        other.map(claims => (claims.repository, claims.owner, claims.event)) ==
          Right(("acme/sync", "acme", Some("schedule"))),
        forged == Left(OidcError.InvalidSignature),
        unnamed == Left(OidcError.MissingRepositoryClaim)
      )
    }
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
