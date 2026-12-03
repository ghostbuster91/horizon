package horizon.auth

import java.text.ParseException as JoseParseException
import java.time.Duration

import scala.jdk.CollectionConverters.*

import cats.effect.{Clock, IO}
import cats.syntax.all.*
import com.nimbusds.jose.crypto.{ECDSAVerifier, RSASSAVerifier}
import com.nimbusds.jose.jwk.{ECKey, JWK, KeyUse, RSAKey}
import com.nimbusds.jose.{JOSEException, JWSVerifier}
import com.nimbusds.jwt.{JWTClaimsSet, SignedJWT}
import org.http4s.Uri

import horizon.db.{GheRepoId, SnapshotKind, Visibility}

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
  *
  * `sha` and `ref` say what the job that minted the token ran for: the commit and ref GHE
  * started it for. They are what an upload's own commit and ref are held to ([[covers]],
  * ADR 0025). `event` is what GHE started the job for (`event_name`); a pull request's job
  * ([[pullRequest]]) runs for the merge commit, not the one worth indexing. `refProtected`
  * is whether GHE protects the ref, which decides what the upload's snapshot may replace
  * (ADR 0026).
  *
  * A token for another repository than the upload's covers it only from a sync repository
  * of the same organization (ADR 0029): [[mayDelegate]], then [[delegatedBy]].
  */
final case class OidcClaims(
    repository: String,
    subject: String,
    repositoryVisibility: Visibility,
    repositoryId: GheRepoId,
    sha: String,
    ref: String,
    refProtected: Boolean,
    event: Option[String]
) {

  /** A job GHE started for a pull request, for its merge commit. Exactly this event:
    * `pull_request_target` runs for the base branch's commit, which its `sha` does name.
    */
  def pullRequest: Boolean = event.contains("pull_request")

  /** The organization (or user) the token's repository belongs to, as its name says. */
  def owner: String = repository.takeWhile(_ != '/')

  /** What can be said of a token for another repository before GHE is asked whether that
    * repository is a sync repository (ADR 0029): it must be of the upload's organization,
    * and not from a pull request's job, which runs a branch's workflow, not the default
    * branch's. `pull_request_target` runs the default branch's workflow, under its ref, and
    * is refused as well: it is how a pull request from anyone reaches a job with a token.
    */
  def mayDelegate(uploadOrg: String): Either[DelegationError, Unit] =
    for {
      _ <- Either.cond(
             owner.equalsIgnoreCase(uploadOrg),
             (),
             DelegationError.OtherOrganization(token = repository, upload = uploadOrg)
           )
      _ <- event match {
             case Some(name @ ("pull_request" | "pull_request_target")) =>
               Left(DelegationError.PullRequest(name))
             case _ => Right(())
           }
    } yield ()

  /** Whether GHE's `designation` of the token's repository lets it upload for others: the
    * App is installed on it for selected repositories, it is still the repository the
    * token was minted for (by GHE's id), and the job ran on its default branch.
    */
  def delegatedBy(designation: SyncDesignation): Either[DelegationError, SyncRepository] =
    designation match {
      case SyncDesignation.NoApp            => Left(DelegationError.NoApp)
      case SyncDesignation.NotInstalled     => Left(DelegationError.NotInstalled(repository))
      case SyncDesignation.AllRepositories  => Left(DelegationError.AllRepositories(repository))
      case SyncDesignation.Designated(sync) =>
        val defaultRef = s"refs/heads/${sync.defaultBranch}"
        for {
          _ <- Either.cond(
                 sync.id == repositoryId,
                 (),
                 DelegationError.OtherRepository(repository)
               )
          _ <- Either.cond(
                 ref == defaultRef,
                 (),
                 DelegationError.NotDefaultBranch(ref, sync.defaultBranch)
               )
        } yield sync
    }

  /** Whether this token covers an upload of `commitSha` on `uploadRef` as a `kind` snapshot
    * (ADR 0025). A token for the right repository is not enough: every branch of a
    * repository can mint one, so without this any job could upload as the head of `main`.
    *
    *   - The ref must be the one GHE started the job for, compared exactly, since git refs
    *     are case-sensitive.
    *   - So must the commit, compared without case since commit ids are hex. Except for a
    *     pull request's job: GHE starts it for the merge commit, which is in nobody's
    *     history, and the token has no claim for the head commit a checkout does have. Its
    *     commit is taken on the job's word, and what that can do is bounded elsewhere: the
    *     upload is filed under the pull request's own ref, and replaces nothing another ref
    *     uploaded (ADR 0026).
    *   - A pull request is not a release, so its job uploads `branch_head` only.
    */
  def covers(
      commitSha: String,
      uploadRef: String,
      kind: SnapshotKind
  ): Either[OidcBindingError, Unit] =
    for {
      _ <- Either.cond(
             ref == uploadRef,
             (),
             OidcBindingError.RefMismatch(token = ref, upload = uploadRef)
           )
      _ <-
        if pullRequest then
          Either.cond(kind != SnapshotKind.Release, (), OidcBindingError.PullRequestRelease(ref))
        else
          Either.cond(
            sha.equalsIgnoreCase(commitSha),
            (),
            OidcBindingError.CommitMismatch(token = sha, upload = commitSha)
          )
    } yield ()
}

/** Why a valid token for the right repository still does not cover an upload
  * ([[OidcClaims.covers]]). Unlike an [[OidcError]], none of these is a reason to try the
  * credential as something else: the token is GHE's, and it is for a different upload.
  */
enum OidcBindingError {
  case CommitMismatch(token: String, upload: String)
  case RefMismatch(token: String, upload: String)
  case PullRequestRelease(ref: String)
}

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
  case MissingShaClaim
  case MissingRefClaim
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
    checked(token, Some(expectedRepo))

  /** [[validate]] for a token whose repository may not be the upload's: everything is
    * checked but which repository it names. The caller decides what a token for another
    * repository may do (ADR 0029: only a sync repository's may do anything).
    */
  def verify(token: String): IO[Either[OidcError, OidcClaims]] =
    checked(token, None)

  private def checked(
      token: String,
      expectedRepo: Option[String]
  ): IO[Either[OidcError, OidcClaims]] =
    IO(SignedJWT.parse(token)).attempt.flatMap {
      case Left(failure) => IO.pure(Left(OidcError.Malformed(failure.getMessage)))
      case Right(signed) => verify(signed, expectedRepo)
    }

  private def verify(
      signed: SignedJWT,
      expectedRepo: Option[String]
  ): IO[Either[OidcError, OidcClaims]] = {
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
      expectedRepo: Option[String]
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
      expectedRepo: Option[String]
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
          _ <- expectedRepo.traverse_(expected =>
                 Either.cond(
                   repository.equalsIgnoreCase(expected),
                   (),
                   OidcError.RepositoryMismatch(repository, expected)
                 )
               )
          subject         <- Option(claims.getSubject).toRight(OidcError.MissingSubjectClaim)
          visibilityClaim <- stringClaim(claims, "repository_visibility")
          claimed         <- visibilityClaim.toRight(OidcError.MissingRepositoryVisibilityClaim)
          visibility      <- Visibility
                          .fromWireName(claimed)
                          .left
                          .map(_ => OidcError.UnknownRepositoryVisibility(claimed))
          repositoryId <- repositoryIdOf(claims)
          shaClaim     <- stringClaim(claims, "sha")
          sha          <- shaClaim.filter(_.nonEmpty).toRight(OidcError.MissingShaClaim)
          refClaim     <- stringClaim(claims, "ref")
          ref          <- refClaim.filter(_.nonEmpty).toRight(OidcError.MissingRefClaim)
          event        <- stringClaim(claims, "event_name")
        } yield OidcClaims(
          repository = repository,
          subject = subject,
          repositoryVisibility = visibility,
          repositoryId = repositoryId,
          sha = sha,
          ref = ref,
          refProtected = refProtectedOf(claims),
          event = event
        )
      }

  /** `ref_protected`, which GHE writes as the string `"true"` or `"false"`. A boolean is
    * read too. Anything else, or no claim, is not protected: the claim only ever grants
    * (a snapshot other jobs cannot replace), so what cannot be read grants nothing.
    */
  private def refProtectedOf(claims: JWTClaimsSet): Boolean =
    Option(claims.getClaim("ref_protected")) match {
      case Some(flag: java.lang.Boolean) => flag.booleanValue
      case Some(text: String)            => text == "true"
      case _                             => false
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
