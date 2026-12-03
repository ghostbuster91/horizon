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

/** A ref GHE says nothing more will be uploaded for (ADR 0028): a pull request that was
  * closed, merged or not, or a branch that was deleted. `ref` is spelled as an upload
  * spells it: `refs/pull/N/merge`, `refs/heads/<branch>`.
  */
final case class GheRefGone(id: Option[GheRepoId], repository: GheRepositoryName, ref: String)

/** GHE's webhook deliveries, as Horizon receives them (ADR 0021): which ones GHE really
  * sent, and what a `repository` event says. And, of a `pull_request` or a `delete` event,
  * which ref it finishes (ADR 0028).
  */
object GheWebhook {

  /** `sha256=<hex>`: the HMAC-SHA256 of the request body, keyed by the webhook's secret. */
  val SignatureHeader: String = "X-Hub-Signature-256"

  /** The event's name: `repository`, `ping`, ... */
  val EventHeader: String = "X-GitHub-Event"

  val RepositoryEvent: String  = "repository"
  val PullRequestEvent: String = "pull_request"
  val DeleteEvent: String      = "delete"
  val PingEvent: String        = "ping"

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

  /** The ref a `pull_request` event finishes: the pull request's own, when the action is
    * `closed`, which GHE sends for a merged pull request and an abandoned one alike. `None`
    * for every other action, of which there are many (`opened`, `synchronize`, `labeled`).
    */
  def pullRequestEvent(body: Json): Either[String, Option[GheRefGone]] =
    body
      .as(using closedPullRequest)
      .leftMap(failure => s"pull_request event: ${failure.message}")

  /** The ref a `delete` event finishes: a deleted branch. `None` for a deleted tag: a
    * release outlives its tag for as long as something depends on it (ADR 0005).
    */
  def deleteEvent(body: Json): Either[String, Option[GheRefGone]] =
    body.as(using deletedBranch).leftMap(failure => s"delete event: ${failure.message}")

  private val PullRequestClosed = "closed"
  private val BranchRefType     = "branch"
  private val BranchPrefix      = "refs/heads/"

  /** Which repository a delivery is about: every event carries the same `repository`. */
  private val named: Decoder[(Option[GheRepoId], GheRepositoryName)] =
    Decoder.instance { cursor =>
      val repository = cursor.downField("repository")
      for {
        name  <- repository.get[String]("name")
        owner <- repository.downField("owner").get[String]("login")
      } yield (
        repository.get[Long]("id").toOption.map(GheRepoId(_)),
        GheRepositoryName(owner, name)
      )
    }

  private val closedPullRequest: Decoder[Option[GheRefGone]] =
    Decoder.instance { cursor =>
      cursor.get[String]("action").flatMap {
        case PullRequestClosed =>
          for {
            number <- cursor.get[Long]("number")
            repo   <- cursor.as(using named)
          } yield Some(GheRefGone(repo._1, repo._2, s"refs/pull/$number/merge"))
        case _ => Right(None)
      }
    }

  /** `ref` is read as a bare branch name (`feature-x`) or as a full `refs/heads/...` ref,
    * so that this does not depend on which of the two a GHE version sends. Any other
    * `refs/...` is not a branch.
    */
  private val deletedBranch: Decoder[Option[GheRefGone]] =
    Decoder.instance { cursor =>
      cursor.get[String]("ref_type").flatMap {
        case BranchRefType =>
          for {
            ref  <- cursor.get[String]("ref")
            repo <- cursor.as(using named)
          } yield {
            val full = if ref.startsWith("refs/") then ref else BranchPrefix + ref
            Option.when(ref.nonEmpty && full.startsWith(BranchPrefix))(
              GheRefGone(repo._1, repo._2, full)
            )
          }
        case _ => Right(None)
      }
    }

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
