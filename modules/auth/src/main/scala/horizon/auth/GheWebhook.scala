package horizon.auth

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import cats.syntax.all.*
import io.circe.{Decoder, Json}
import scodec.bits.ByteVector

import horizon.db.{GheRepoId, Visibility}

/** A repository as a webhook delivery names it. */
final case class GheRepositoryName(owner: String, name: String) {
  def render: String = s"$owner/$name"
}

/** What one delivery of GHE's `repository` webhook event says, as far as Horizon acts on it
  * (ADR 0021, 0023): which repository it is about, by GHE's own id, what GHE calls it now,
  * how visible GHE says it is, and the name it stopped having, if this event took one away.
  */
final case class GheRepositoryEvent(
    action: String,
    /** GHE's id for the repository. Every delivery carries one; `None` only for a payload
      * that somehow does not, which is then acted on by name alone.
      */
    id: Option[GheRepoId],
    repository: GheRepositoryName,
    visibility: Visibility,
    /** `renamed`: the same owner under the old name. `transferred`: the old owner. */
    formerly: Option[GheRepositoryName]
) {

  def deleted: Boolean = action == GheRepositoryEvent.Deleted

  /** The names that no longer lead to this repository on GHE: its own when GHE deleted it,
    * its former one when GHE renamed or moved it.
    */
  def retired: List[GheRepositoryName] =
    if deleted then List(repository) else formerly.toList

  /** The repository this event leaves standing, with GHE's current visibility for it. */
  def standing: Option[(GheRepositoryName, Visibility)] =
    Option.when(!deleted)((repository, visibility))
}

object GheRepositoryEvent {
  val Deleted: String     = "deleted"
  val Renamed: String     = "renamed"
  val Transferred: String = "transferred"
}

/** GHE's webhook deliveries, as Horizon receives them (ADR 0021): which ones GHE really
  * sent, and what a `repository` event says.
  */
object GheWebhook {

  /** `sha256=<hex>`: the HMAC-SHA256 of the request body, keyed by the webhook's secret. */
  val SignatureHeader: String = "X-Hub-Signature-256"

  /** The event's name: `repository`, `ping`, ... */
  val EventHeader: String = "X-GitHub-Event"

  val RepositoryEvent: String = "repository"
  val PingEvent: String       = "ping"

  private val SignaturePrefix = "sha256="
  private val Algorithm       = "HmacSHA256"

  /** The secret as GHE keys the HMAC with it: the UTF-8 bytes of what the operator typed
    * into the webhook's "Secret" field.
    */
  def secret(value: String): ByteVector = ByteVector.view(value.getBytes(UTF_8))

  /** Whether `signature`, the delivery's [[SignatureHeader]], is the HMAC of exactly
    * `body` under `secret`. Compared in constant time: the caller is anyone who can reach
    * the endpoint, guessing.
    */
  def signed(secret: ByteVector, body: ByteVector, signature: String): Boolean =
    Option
      .when(signature.startsWith(SignaturePrefix))(signature.drop(SignaturePrefix.length))
      .flatMap(ByteVector.fromHex(_))
      .exists(claimed => MessageDigest.isEqual(claimed.toArray, hmac(secret, body).toArray))

  /** `sha256=<hex>` for `body`, the header GHE would send. */
  def signature(secret: ByteVector, body: ByteVector): String =
    SignaturePrefix + hmac(secret, body).toHex

  private def hmac(secret: ByteVector, body: ByteVector): ByteVector = {
    val mac = Mac.getInstance(Algorithm)
    mac.init(SecretKeySpec(secret.toArray, Algorithm))
    ByteVector.view(mac.doFinal(body.toArray))
  }

  /** The body of a `repository` event. */
  def repositoryEvent(body: Json): Either[String, GheRepositoryEvent] =
    body.as(using event).leftMap(failure => s"repository event: ${failure.message}")

  /** `changes` is read leniently. GHE's reference documents that a `renamed` and a
    * `transferred` delivery carry it, not its shape, so a delivery whose old name cannot be
    * found still says how visible the repository is now; it only cannot retire a name.
    */
  private val event: Decoder[GheRepositoryEvent] =
    Decoder.instance { cursor =>
      val repository = cursor.downField("repository")
      val changes    = cursor.downField("changes")
      for {
        action     <- cursor.get[String]("action")
        name       <- repository.get[String]("name")
        owner      <- repository.downField("owner").get[String]("login")
        visibility <- repository.as(using GheRepositoryLookup.visibility)
      } yield {
        val oldName =
          changes.downField("repository").downField("name").get[String]("from").toOption
        val oldOwner = {
          val from = changes.downField("owner").downField("from")
          from
            .downField("organization")
            .get[String]("login")
            .orElse(from.downField("user").get[String]("login"))
            .toOption
        }
        val formerly = action match {
          case GheRepositoryEvent.Renamed     => oldName.map(GheRepositoryName(owner, _))
          case GheRepositoryEvent.Transferred => oldOwner.map(GheRepositoryName(_, name))
          case _                              => None
        }
        GheRepositoryEvent(
          action,
          repository.get[Long]("id").toOption.map(GheRepoId(_)),
          GheRepositoryName(owner, name),
          visibility,
          formerly
        )
      }
    }
}
