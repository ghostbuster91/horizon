package horizon.auth

import scala.jdk.CollectionConverters.*

import cats.effect.{Clock, IO}
import com.nimbusds.jose.JWSVerifier
import com.nimbusds.jose.crypto.{ECDSAVerifier, RSASSAVerifier}
import com.nimbusds.jose.jwk.{ECKey, JWK, RSAKey}
import com.nimbusds.jwt.SignedJWT
import org.http4s.Uri

/** GHE's own OIDC issuer and audience, and where its JWKS lives — the GHE Actions
  * equivalent of a standard OIDC discovery document's `issuer` and `jwks_uri`, pinned
  * explicitly rather than fetched from `/.well-known/openid-configuration` because there
  * is exactly one provider here and nothing to discover.
  */
final case class GheActionsOidcConfig(issuer: String, audience: String, jwksUri: Uri)

/** The claims spec §5's upload authorization actually needs, out of everything a GHE
  * Actions OIDC token carries.
  */
final case class OidcClaims(repository: String, subject: String)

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
  case MissingRepositoryClaim
  case RepositoryMismatch(claimed: String, expected: String)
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

  private def verify(signed: SignedJWT, expectedRepo: String): IO[Either[OidcError, OidcClaims]] =
    jwks.current.flatMap { keySet =>
      val keyId      = Option(signed.getHeader.getKeyID)
      val candidates = keyId match {
        case Some(kid) => Option(keySet.getKeyByKeyId(kid)).toList
        case None      => keySet.getKeys.asScala.toList
      }
      candidates match {
        case Nil  => IO.pure(Left(OidcError.UnknownSigningKey(keyId)))
        case keys =>
          verifierFor(keys) match {
            case Left(error)      => IO.pure(Left(error))
            case Right(verifiers) => checkSignatureAndClaims(signed, verifiers, expectedRepo)
          }
      }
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

  private def checkSignatureAndClaims(
      signed: SignedJWT,
      verifiers: List[JWSVerifier],
      expectedRepo: String
  ): IO[Either[OidcError, OidcClaims]] =
    if !verifiers.exists(signed.verify) then IO.pure(Left(OidcError.InvalidSignature))
    else
      Clock[IO].realTimeInstant.map { now =>
        val claims = signed.getJWTClaimsSet
        val issuer = Option(claims.getIssuer)
        for {
          _       <- issuer.filter(_ == config.issuer).toRight(OidcError.WrongIssuer(issuer))
          audience = claims.getAudience.asScala.toList
          _       <-
            Either.cond(audience.contains(config.audience), (), OidcError.WrongAudience(audience))
          _ <- Option(claims.getExpirationTime)
                 .filter(_.toInstant.isAfter(now))
                 .toRight(OidcError.Expired)
          repository <-
            Option(claims.getStringClaim("repository")).toRight(OidcError.MissingRepositoryClaim)
          // The spec's own emphasis: *exactly* this repository, nothing looser than
          // string equality — a prefix or case-insensitive match would let one
          // repository's job claim to be a different one.
          _ <- Either.cond(
                 repository == expectedRepo,
                 (),
                 OidcError.RepositoryMismatch(repository, expectedRepo)
               )
        } yield OidcClaims(repository = repository, subject = claims.getSubject)
      }
}

object GheActionsOidc {
  def instance(jwks: JwksSource[IO], config: GheActionsOidcConfig): GheActionsOidc =
    new GheActionsOidc(jwks, config)
}
