package horizon.auth

import io.circe.Json
import io.circe.syntax.*
import scodec.bits.ByteVector
import weaver.SimpleIOSuite

import horizon.db.{GheRepoId, Visibility}

/** GHE's webhook deliveries (ADR 0021): which ones carry GHE's signature, and what a
  * `repository` event is read as.
  */
object GheWebhookSuite extends SimpleIOSuite {

  private val secret = GheWebhook.secret("It's a Secret to Everybody")
  private val body   = ByteVector.view("Hello, World!".getBytes("UTF-8"))

  pureTest("the signature is GitHub's documented HMAC-SHA256 of the body") {
    // The worked example from GitHub's "Validating webhook deliveries".
    val documented = "sha256=757107ea0eb2509fc211221cce984b8a37570b6d7586c22c46f4379c8b043e17"
    expect.all(
      GheWebhook.signature(secret, body) == documented,
      GheWebhook.signed(secret, body, documented)
    )
  }

  pureTest("another secret, another body, or a malformed header is not signed") {
    val good = GheWebhook.signature(secret, body)
    expect.all(
      !GheWebhook.signed(GheWebhook.secret("another"), body, good),
      !GheWebhook.signed(secret, body ++ ByteVector(0x21), good),
      !GheWebhook.signed(secret, body, good.stripPrefix("sha256=")),
      !GheWebhook.signed(secret, body, "sha1=" + good.stripPrefix("sha256=")),
      !GheWebhook.signed(secret, body, "sha256=not-hex"),
      !GheWebhook.signed(secret, body, "sha256="),
      !GheWebhook.signed(secret, body, "")
    )
  }

  private def repository(
      owner: String = "acme",
      name: String = "widgets",
      fields: List[(String, Json)] =
        List("visibility" -> "private".asJson, "private" -> true.asJson)
  ): Json =
    Json.obj(
      (List(
        "id"        -> 1296269.asJson,
        "name"      -> name.asJson,
        "full_name" -> s"$owner/$name".asJson,
        "owner"     -> Json.obj("login" -> owner.asJson)
      ) ++ fields)*
    )

  private def event(action: String, repo: Json, changes: Option[Json] = None): Json =
    Json.obj(
      (List("action" -> action.asJson, "repository" -> repo) ++ changes.map("changes" -> _))*
    )

  pureTest("privatized names the repository and GHE's visibility for it, and retires nothing") {
    val read = GheWebhook.repositoryEvent(event("privatized", repository()))
    expect.all(
      read.map(_.id) == Right(Some(GheRepoId(1296269L))),
      read.map(_.repository) == Right(GheRepositoryName("acme", "widgets")),
      read.map(_.visibility) == Right(Visibility.Private),
      read.map(_.retired) == Right(Nil),
      read.map(_.standing) ==
        Right(Some((GheRepositoryName("acme", "widgets"), Visibility.Private)))
    )
  }

  pureTest("deleted retires the repository's own name and leaves nothing standing") {
    val read = GheWebhook.repositoryEvent(event("deleted", repository()))
    expect.all(
      read.map(_.retired) == Right(List(GheRepositoryName("acme", "widgets"))),
      read.map(_.standing) == Right(None)
    )
  }

  pureTest("renamed retires the old name under the same owner") {
    val changes = Json.obj(
      "repository" -> Json.obj("name" -> Json.obj("from" -> "gadgets".asJson))
    )
    val read = GheWebhook.repositoryEvent(event("renamed", repository(), Some(changes)))
    expect.all(
      read.map(_.retired) == Right(List(GheRepositoryName("acme", "gadgets"))),
      read.map(_.standing.map(_._1)) == Right(Some(GheRepositoryName("acme", "widgets")))
    )
  }

  pureTest("transferred retires the old owner, whether an organization or a user") {
    def from(kind: String): Json =
      Json.obj(
        "owner" -> Json.obj("from" -> Json.obj(kind -> Json.obj("login" -> "old-owner".asJson)))
      )
    val fromOrg =
      GheWebhook.repositoryEvent(event("transferred", repository(), Some(from("organization"))))
    val fromUser =
      GheWebhook.repositoryEvent(event("transferred", repository(), Some(from("user"))))
    expect.all(
      fromOrg.map(_.retired) == Right(List(GheRepositoryName("old-owner", "widgets"))),
      fromUser.map(_.retired) == Right(List(GheRepositoryName("old-owner", "widgets")))
    )
  }

  pureTest("a rename whose old name cannot be found still says how visible the repository is") {
    val read = GheWebhook.repositoryEvent(event("renamed", repository(), Some(Json.obj())))
    expect.all(
      read.map(_.retired) == Right(Nil),
      read.map(_.visibility) == Right(Visibility.Private)
    )
  }

  pureTest("visibility falls back to `private` the way a REST answer's does") {
    def visibilityOf(fields: List[(String, Json)]): Either[String, Visibility] =
      GheWebhook.repositoryEvent(event("edited", repository(fields = fields))).map(_.visibility)
    expect.all(
      visibilityOf(List("visibility" -> "internal".asJson, "private" -> true.asJson)) ==
        Right(Visibility.Internal),
      visibilityOf(List("private" -> false.asJson)) == Right(Visibility.Public),
      visibilityOf(List("private" -> true.asJson)) == Right(Visibility.Private),
      visibilityOf(Nil) == Right(Visibility.Private),
      visibilityOf(List("visibility" -> "secret".asJson)).isLeft
    )
  }

  pureTest("a body that is not a repository event is refused") {
    expect.all(
      GheWebhook.repositoryEvent(Json.obj("zen" -> "Keep it logically awesome.".asJson)).isLeft,
      GheWebhook.repositoryEvent(Json.obj("action" -> "deleted".asJson)).isLeft
    )
  }

  private val widgets = GheRepositoryName("acme", "widgets")

  private def pullRequest(action: String, number: Option[Int] = Some(42)): Json =
    Json.obj(
      (List("action" -> action.asJson, "repository" -> repository()) ++
        number.map("number" -> _.asJson))*
    )

  pureTest("a closed pull request finishes its own ref; every other action finishes none") {
    expect.all(
      GheWebhook.pullRequestEvent(pullRequest("closed")) ==
        Right(Some(GheRefGone(Some(GheRepoId(1296269L)), widgets, "refs/pull/42/merge"))),
      GheWebhook.pullRequestEvent(pullRequest("opened")) == Right(None),
      GheWebhook.pullRequestEvent(pullRequest("synchronize")) == Right(None),
      GheWebhook.pullRequestEvent(pullRequest("reopened")) == Right(None),
      // Not read past its action, so a delivery of no interest is never a 400.
      GheWebhook.pullRequestEvent(Json.obj("action" -> "labeled".asJson)) == Right(None),
      GheWebhook.pullRequestEvent(pullRequest("closed", number = None)).isLeft,
      GheWebhook.pullRequestEvent(Json.obj("zen" -> "Keep it logically awesome.".asJson)).isLeft
    )
  }

  private def deleted(ref: String, refType: String): Json =
    Json.obj("ref" -> ref.asJson, "ref_type" -> refType.asJson, "repository" -> repository())

  pureTest("a deleted branch finishes its ref, bare or in full; a deleted tag finishes none") {
    def gone(ref: String) = Right(Some(GheRefGone(Some(GheRepoId(1296269L)), widgets, ref)))
    expect.all(
      GheWebhook.deleteEvent(deleted("feature/x", "branch")) == gone("refs/heads/feature/x"),
      GheWebhook.deleteEvent(deleted("refs/heads/feature/x", "branch")) ==
        gone("refs/heads/feature/x"),
      GheWebhook.deleteEvent(deleted("v1.0.0", "tag")) == Right(None),
      // A branch delivery naming something that is not a branch finishes nothing.
      GheWebhook.deleteEvent(deleted("refs/tags/v1.0.0", "branch")) == Right(None),
      GheWebhook.deleteEvent(deleted("", "branch")) == Right(None),
      GheWebhook.deleteEvent(Json.obj("ref" -> "main".asJson)).isLeft
    )
  }
}
