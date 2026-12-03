package horizon.auth

import java.security.KeyFactory
import java.security.interfaces.RSAPrivateKey
import java.security.spec.{PKCS8EncodedKeySpec, RSAPrivateCrtKeySpec}
import java.time.{Duration, Instant}
import java.util.{Base64, Date}

import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.{JWSAlgorithm, JWSHeader}
import com.nimbusds.jwt.{JWTClaimsSet, SignedJWT}

/** Horizon's own GHE App (ADR 0029): its id and the private key GHE issued for it. The App
  * asks for nothing but `Metadata: read`. Installing it on a repository is how an
  * organization's owner makes that repository a sync repository, one whose Actions jobs
  * may upload for the organization's other repositories.
  *
  * `appId` is the App's numeric id, from its settings page. The key signs the short JWTs
  * the App authenticates with, and is never sent anywhere.
  */
final case class GheAppConfig(appId: String, privateKey: RSAPrivateKey) {

  /** Not the key: config is logged on a failed start. */
  override def toString: String = s"GheAppConfig($appId, <private key>)"
}

object GheAppConfig {

  /** The App's key in the PEM GHE hands out: PKCS#1 (`BEGIN RSA PRIVATE KEY`), as
    * downloaded from the App's settings, or PKCS#8 (`BEGIN PRIVATE KEY`), as `openssl
    * pkcs8` converts it. An environment variable that lost its newlines to `\n` escapes is
    * read too. The error never quotes the key.
    */
  def fromPem(appId: String, pem: String): Either[String, GheAppConfig] = {
    val text                                = pem.replace("\\n", "\n").trim
    def body(label: String): Option[String] = {
      val begin = s"-----BEGIN $label-----"
      val end   = s"-----END $label-----"
      Option.when(text.startsWith(begin) && text.endsWith(end))(
        text.stripPrefix(begin).stripSuffix(end)
      )
    }
    def der(base64: String): Either[String, Array[Byte]] =
      try Right(Base64.getMimeDecoder.decode(base64))
      catch case _: IllegalArgumentException => Left("the App's private key is not valid base64")
    def rsa(spec: java.security.spec.KeySpec): Either[String, RSAPrivateKey] =
      try
        KeyFactory.getInstance("RSA").generatePrivate(spec) match {
          case key: RSAPrivateKey => Right(key)
          case _                  => Left("the App's private key is not an RSA key")
        }
      catch
        case _: java.security.GeneralSecurityException | _: IllegalArgumentException =>
          Left("the App's private key could not be read")
    for {
      _   <- Either.cond(appId.nonEmpty && appId.forall(_.isDigit), (), "the App id must be a number")
      key <- (body("RSA PRIVATE KEY"), body("PRIVATE KEY")) match {
               case (Some(pkcs1), _) => der(pkcs1).flatMap(bytes => pkcs1Spec(bytes).flatMap(rsa))
               case (_, Some(pkcs8)) => der(pkcs8).flatMap(bytes => rsa(PKCS8EncodedKeySpec(bytes)))
               case _                =>
                 Left("the App's private key must be a PEM 'RSA PRIVATE KEY' or 'PRIVATE KEY'")
             }
    } yield GheAppConfig(appId, key)
  }

  private def pkcs1Spec(der: Array[Byte]): Either[String, RSAPrivateCrtKeySpec] =
    try {
      val key = org.bouncycastle.asn1.pkcs.RSAPrivateKey.getInstance(der)
      Right(
        RSAPrivateCrtKeySpec(
          key.getModulus,
          key.getPublicExponent,
          key.getPrivateExponent,
          key.getPrime1,
          key.getPrime2,
          key.getExponent1,
          key.getExponent2,
          key.getCoefficient
        )
      )
    } catch
      case _: IllegalArgumentException | _: ClassCastException =>
        Left("the App's private key could not be read")
}

/** The JWT a GHE App authenticates as itself with, for the few calls made as the App and
  * not as one of its installations: finding an installation and minting its token.
  */
object GheAppJwt {

  /** GHE refuses a JWT that lives longer than ten minutes. */
  val Lifetime: Duration = Duration.ofMinutes(9)

  /** Backdated, as GHE recommends, so a clock a little ahead of GHE's is not refused. */
  val Backdate: Duration = Duration.ofSeconds(60)

  def sign(app: GheAppConfig, now: Instant): String = {
    val claims = JWTClaimsSet
      .Builder()
      .issuer(app.appId)
      .issueTime(Date.from(now.minus(Backdate)))
      .expirationTime(Date.from(now.plus(Lifetime)))
      .build()
    val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).build(), claims)
    jwt.sign(RSASSASigner(app.privateKey))
    jwt.serialize()
  }
}
