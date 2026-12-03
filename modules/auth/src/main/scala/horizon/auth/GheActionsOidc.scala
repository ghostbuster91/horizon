package horizon.auth

import java.text.ParseException as JoseParseException
import java.time.Duration

import scala.jdk.CollectionConverters.*

import cats.effect.{Clock, IO}
import com.nimbusds.jose.crypto.{ECDSAVerifier, RSASSAVerifier}
import com.nimbusds.jose.jwk.{ECKey, JWK, KeyUse, RSAKey}
import com.nimbusds.jose.{JOSEException, JWSVerifier}
import com.nimbusds.jwt.{JWTClaimsSet, SignedJWT}
import org.http4s.Uri

import horizon.db.{GheRepoId, Visibility}

/** GHE's own OIDC issuer and audience, and where its JWKS lives — the GHE Actions
  * equivalent of a standard OIDC discovery document's `issuer` and `jwks_uri`, pinned
  * explicitly rather than fetched from `/.well-known/openid-configuration` because there
  * is exactly one provider here and nothing to discover.
  */
final case class GheActionsOidcConfig(issuer: String, audience: String, jwksUri: Uri)

/** The claims spec §5's upload authorization actually needs, out of everything a GHE
  * Actions OIDC token carries. `repositoryVisibility` is GHE's own, signed answer to how
  * visible the repository is, which is what Horizon records for it (ADR 0018) — never the
  * uploader's word. `repositoryId` is GHE's own id for it, which is what says which
  * repository this is when names have changed hands (ADR 0023).
  */
final case class OidcClaims(
    repository: String,
    subject: String,
    repositoryVisibility: Visibility,
    repositoryId: GheRepoId
)

/** Why a token failed to authorize an upload — spec §5: "Horizon validates it against the
  * GHE OIDC JWKS and authorizes an upload for *exactly* the repository named in the
  * `repository` claim." Every case here is a reason that authorization has to be refused,
  * not an implementation detail to log and move past.
  */
enum OidcError {
  case Malformed(detail: String)
  case UnknownSigningKey(keyId: Option[String])
  case InvalidSignature
  case WrongIssuer(claimed: Option[String])
  case WrongAudience(claimed: List[String])
  case Expired
  case NotYetValid
  case MissingRepositoryClaim
  case RepositoryMismatch(claimed: String, expected: String)
  case MissingSubjectClaim
  case MissingRepositoryVisibilityClaim
  case UnknownRepositoryVisibility(claimed: String)
  case MissingRepositoryIdClaim
  case InvalidRepositoryId(claimed: String)
}

/** Spec §5's primary CI authentication path: "CI presents the OIDC token minted by GHE
  * Actions. Horizon validates it against the GHE OIDC JWKS and authorizes an upload for
  * *exactly* the repository named in the `repository` claim." No state of its own —
  * [[JwksSource]] holds the one thing that changes (the key set), everything else here is
  * a pure function of a token and the expected repo.
  */
final class GheActionsOidc private (jwks: JwksSource[IO], config: GheActionsOidcConfig) {

  /** `expectedRepo` is `"org/name"`, exactly as it would appear in the `repository`
    * claim — the caller (the upload handshake) supplies it from the repo the CI job
    * claims to be uploading for, and this method's whole job is refusing to take that
    * claim's word for it.
    */
  def validate(token: String, expectedRepo: String): IO[Either[OidcError, OidcClaims]] =
    IO(SignedJWT.parse(token)).attempt.flatMap {
      case Left(failure) => IO.pure(Left(OidcError.Malformed(failure.getMessage)))
      case Right(signed) => verify(signed, expectedRepo)
    }

  private def verify(signed: SignedJWT, expectedRepo: String): IO[Either[OidcError, OidcClaims]] = {
    val keyId = Option(signed.getHeader.getKeyID)

    def candidatesOf(keySet: com.nimbusds.jose.jwk.JWKSet): List[JWK] = {
      val matched = keyId match {
        case Some(kid) => Option(keySet.getKeyByKeyId(kid)).toList
        case None      => keySet.getKeys.asScala.toList
      }
      // Only consider keys usable for signature verification (an encryption-only JWK
      // in the set must never be used to verify a token).
      matched.filter(key => Option(key.getKeyUse).forall(_ == KeyUse.SIGNATURE))
    }

    jwks.current.flatMap { keySet =>
      candidatesOf(keySet) match {
        case Nil =>
          // An unknown kid is exactly what mid-rotation looks like: the cache still
          // holds the set GHE is retiring. Force one refresh before failing closed,
          // rather than rejecting every job token until the TTL happens to lapse.
          jwks.forceRefresh.flatMap { refreshed =>
            candidatesOf(refreshed) match {
              case Nil  => IO.pure(Left(OidcError.UnknownSigningKey(keyId)))
              case keys => verifyWithKeys(signed, keys, expectedRepo)
            }
          }
        case keys => verifyWithKeys(signed, keys, expectedRepo)
      }
    }
  }

  private def verifyWithKeys(
      signed: SignedJWT,
      keys: List[JWK],
      expectedRepo: String
  ): IO[Either[OidcError, OidcClaims]] =
    verifierFor(keys) match {
      case Left(error)      => IO.pure(Left(error))
      case Right(verifiers) => checkSignatureAndClaims(signed, verifiers, expectedRepo)
    }

  private def verifierFor(keys: List[JWK]): Either[OidcError, List[JWSVerifier]] =
    keys.foldRight(Right(Nil): Either[OidcError, List[JWSVerifier]]) { (key, acc) =>
      val verifier = key match {
        case rsa: RSAKey => Right(RSASSAVerifier(rsa))
        case ec: ECKey   => Right(ECDSAVerifier(ec))
        case other       => Left(OidcError.Malformed(s"unsupported JWK key type: ${other.getKeyType}"))
      }
      for {
        tail <- acc
        head <- verifier
      } yield head :: tail
    }

  /** A verifier built from a key whose algorithm doesn't match the JWS header (e.g. an
    * RSA verifier tried against an EC-signed token in a JWKS that mixes both families,
    * with no `kid` to pick the right one up front) makes Nimbus's `verify` throw
    * [[JOSEException]] rather than return `false` — caught here so one mismatched key
    * just fails over to the next candidate instead of aborting the whole attempt.
    */
  private def triesToVerify(signed: SignedJWT, verifier: JWSVerifier): Boolean =
    try signed.verify(verifier)
    catch case _: JOSEException => false

  private def checkSignatureAndClaims(
      signed: SignedJWT,
      verifiers: List[JWSVerifier],
      expectedRepo: String
  ): IO[Either[OidcError, OidcClaims]] =
    if !verifiers.exists(triesToVerify(signed, _)) then IO.pure(Left(OidcError.InvalidSignature))
    else
      Clock[IO].realTimeInstant.map { now =>
        val parsedClaims =
          try Right(signed.getJWTClaimsSet)
          catch case failure: JoseParseException => Left(OidcError.Malformed(failure.getMessage))
        for {
          claims  <- parsedClaims
          issuer   = Option(claims.getIssuer)
          _       <- issuer.filter(_ == config.issuer).toRight(OidcError.WrongIssuer(issuer))
          audience = claims.getAudience.asScala.toList
          _       <-
            Either.cond(audience.contains(config.audience), (), OidcError.WrongAudience(audience))
          _ <- Option(claims.getExpirationTime)
                 .filter(_.toInstant.plus(GheActionsOidc.ClockSkew).isAfter(now))
                 .toRight(OidcError.Expired)
          _ <- Option(claims.getNotBeforeTime) match {
                 case Some(nbf) if nbf.toInstant.minus(GheActionsOidc.ClockSkew).isAfter(now) =>
                   Left(OidcError.NotYetValid)
                 case _ => Right(())
               }
          repositoryClaim <- stringClaim(claims, "repository")
          repository      <- repositoryClaim.toRight(OidcError.MissingRepositoryClaim)
          // GHE repository slugs are case-insensitive (and Horizon indexes `repo` on
          // `lower(ghe_org), lower(ghe_name)`), so compare exact slugs case-insensitively:
          // a repo registered as `acme/widget` still matches an Actions claim `Acme/Widget`
          // during `finalizeIndexUpload`, while prefixes and other repos remain refused.
          _ <- Either.cond(
                 repository.equalsIgnoreCase(expectedRepo),
                 (),
                 OidcError.RepositoryMismatch(repository, expectedRepo)
               )
          subject         <- Option(claims.getSubject).toRight(OidcError.MissingSubjectClaim)
          visibilityClaim <- stringClaim(claims, "repository_visibility")
          claimed         <- visibilityClaim.toRight(OidcError.MissingRepositoryVisibilityClaim)
          visibility      <- Visibility
                          .fromWireName(claimed)
                          .left
                          .map(_ => OidcError.UnknownRepositoryVisibility(claimed))
          repositoryId <- repositoryIdOf(claims)
        } yield OidcClaims(
          repository = repository,
          subject = subject,
          repositoryVisibility = visibility,
          repositoryId = repositoryId
        )
      }

  /** `repository_id`, which GHE writes as a string of digits (`"74"`). A number is read
    * too; anything else, or no claim at all, refuses the token, as a missing visibility
    * does: an upload that does not say which repository it is cannot be filed under one.
    */
  private def repositoryIdOf(claims: JWTClaimsSet): Either[OidcError, GheRepoId] =
    Option(claims.getClaim("repository_id")) match {
      case None                           => Left(OidcError.MissingRepositoryIdClaim)
      case Some(number: java.lang.Number) => Right(GheRepoId(number.longValue))
      case Some(text: String)             =>
        text.toLongOption.map(GheRepoId(_)).toRight(OidcError.InvalidRepositoryId(text))
      case Some(other) => Left(OidcError.InvalidRepositoryId(other.toString))
    }

  /** [[JWTClaimsSet.getStringClaim]] throws a checked `ParseException` when the named
    * claim is present but isn't a JSON string (e.g. `repository` sent as a number or
    * object) — caught here so a malformed claim fails closed with a defined
    * [[OidcError]] instead of an unhandled exception escaping the `Either` chain above.
    */
  private def stringClaim(claims: JWTClaimsSet, name: String): Either[OidcError, Option[String]] =
    try Right(Option(claims.getStringClaim(name)))
    catch
      case e: JoseParseException =>
        Left(OidcError.Malformed(s"claim '$name' is not a string: ${e.getMessage}"))
}

object GheActionsOidc {

  /** Tolerates minor NTP clock drift between GHE Actions runners and Horizon so freshly
    * minted tokens with `nbf = iat = now` are not spuriously rejected.
    */
  val ClockSkew: Duration = Duration.ofSeconds(30)

  def instance(jwks: JwksSource[IO], config: GheActionsOidcConfig): GheActionsOidc =
    new GheActionsOidc(jwks, config)
}
