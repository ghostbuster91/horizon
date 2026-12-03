package horizon.api

import java.time.Instant

import scala.concurrent.duration.*

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.headers.Authorization
import org.http4s.{AuthScheme, Credentials, Header, Headers, Method, Request, Response, Status, Uri}
import org.typelevel.ci.CIString
import scodec.bits.ByteVector
import weaver.SimpleIOSuite
import zio.interop.catz.*
import zio.{Runtime, Task, Unsafe}

import horizon.api.http.{GheWebhookRoutes, ViewerLayer}
import horizon.auth.{
  AppUsers,
  AuthenticatedSession,
  GheGrants,
  GheWebhook,
  RepoGrants,
  UserId,
  UserSessions
}
import horizon.db.Jdbc.*
import horizon.db.{GheRepoId, Rows}
import horizon.scip.RepoId

/** `POST /webhooks/ghe` (ADR 0021, 0023), against a real database: only GHE's deliveries are
  * acted on; one can hide a repository but never expose it; and a row that knows its GHE
  * id follows its repository's name without that changing who may read it.
  */
object GheWebhookRoutesSuite extends SimpleIOSuite {

  private given IORuntime = IORuntime.global

  private val harness = ApiHarness.create("api_ghe_webhook")
  private val secret  = GheWebhook.secret("webhook-secret")

  private def runZio[A](task: Task[A]): IO[A] =
    IO.fromFuture(IO(Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))))

  private def visibilityOf(org: String, name: String): IO[String] =
    IO(
      harness.database.withConnection(
        _.queryOne("SELECT visibility FROM repo WHERE ghe_org = ? AND ghe_name = ?", org, name)(
          _.getString(1)
        )
      )
    )

  /** `id` defaults to one no row has, which is a delivery about a repository Horizon
    * knows by name alone, if at all.
    */
  private def repository(
      owner: String,
      name: String,
      visibility: String,
      id: Long = 999001L
  ): Json =
    Json.obj(
      "id"         -> id.asJson,
      "name"       -> name.asJson,
      "full_name"  -> s"$owner/$name".asJson,
      "owner"      -> Json.obj("login" -> owner.asJson),
      "private"    -> (visibility != "public").asJson,
      "visibility" -> visibility.asJson
    )

  private def event(action: String, repo: Json, changes: Option[Json] = None): ByteVector =
    bytes(
      Json
        .obj(
          (List("action" -> action.asJson, "repository" -> repo) ++ changes.map("changes" -> _))*
        )
        .noSpaces
    )

  private def bytes(text: String): ByteVector = ByteVector.view(text.getBytes("UTF-8"))

  /** A delivery as GHE sends it; `signature` overrides the header for the forged ones. */
  private def deliver(
      body: ByteVector,
      event: String = GheWebhook.RepositoryEvent,
      signature: Option[String] = Some("valid")
  ): IO[(Response[Task], String)] =
    harness.withResources { resources =>
      val signed = signature.map {
        case "valid" => GheWebhook.signature(secret, body)
        case forged  => forged
      }
      val headers = Headers(
        Header.Raw(CIString(GheWebhook.EventHeader), event) ::
          signed.map(Header.Raw(CIString(GheWebhook.SignatureHeader), _)).toList
      )
      val request = Request[Task](Method.POST, Uri.unsafeFromString("/webhooks/ghe"))
        .withBodyStream(fs2.Stream.chunk(fs2.Chunk.byteVector(body)))
        .withHeaders(headers)
      for {
        response <- runZio(GheWebhookRoutes.routes(resources, secret).orNotFound.run(request))
        text     <- runZio(response.bodyText.compile.string)
      } yield (response, text)
    }

  test("a delivery without GHE's signature is refused and changes nothing") {
    val _    = harness.repo("forged", "widgets", "internal")
    val body = event("privatized", repository("forged", "widgets", "private"))
    for {
      unsigned <- deliver(body, signature = None)
      wrongKey <- deliver(
                    body,
                    signature = Some(GheWebhook.signature(GheWebhook.secret("guess"), body))
                  )
      otherBody <- deliver(
                     body,
                     signature = Some(
                       GheWebhook.signature(
                         secret,
                         event("privatized", repository("forged", "other", "private"))
                       )
                     )
                   )
      recorded <- visibilityOf("forged", "widgets")
    } yield expect.all(
      unsigned._1.status == Status.Forbidden,
      wrongKey._1.status == Status.Forbidden,
      otherBody._1.status == Status.Forbidden,
      recorded == "internal"
    )
  }

  test("privatized hides the repository from a signed-in human at once") {
    val _      = harness.repo("acme", "widgets", "internal")
    val viewer = ViewerContext(
      RequestIdentity.Human(AuthenticatedSession(UserId(1L), "octocat", "t", Nil, Instant.MAX)),
      RepoAccess.signedIn(Set.empty)
    )
    val byName         = """{ repository(owner: "acme", name: "widgets") { name } }"""
    def seen: IO[Json] =
      harness.withEnv(env => CrossRepoIngest.graphql[Json](env, viewer, byName, "repository"))
    for {
      before   <- seen
      response <- deliver(event("privatized", repository("acme", "widgets", "private")))
      after    <- seen
      recorded <- visibilityOf("acme", "widgets")
    } yield expect.all(
      !before.isNull,
      response._1.status == Status.Ok,
      response._2.contains("acme/widgets"),
      after.isNull,
      recorded == "private"
    )
  }

  test("a delivery never exposes: publicized leaves a private repository private") {
    val _ = harness.repo("acme", "vault", "private")
    for {
      response <- deliver(event("publicized", repository("acme", "vault", "public")))
      recorded <- visibilityOf("acme", "vault")
    } yield expect.all(
      response._1.status == Status.Ok,
      response._2 == """{"hidden":[],"renamed":[]}""",
      recorded == "private"
    )
  }

  test(
    "any repository event carries GHE's visibility, so an internal one becoming private is seen"
  ) {
    val _ = harness.repo("acme", "edited", "internal")
    deliver(event("edited", repository("acme", "edited", "private"))) *>
      visibilityOf("acme", "edited").map(recorded => expect(recorded == "private"))
  }

  test("renamed, for rows with no GHE id: the old name is hidden and the new one tightened") {
    val _       = harness.repo("acme", "old-name", "public")
    val _       = harness.repo("acme", "new-name", "public")
    val changes =
      Json.obj("repository" -> Json.obj("name" -> Json.obj("from" -> "old-name".asJson)))
    for {
      response <-
        deliver(event("renamed", repository("acme", "new-name", "internal"), Some(changes)))
      old     <- visibilityOf("acme", "old-name")
      renamed <- visibilityOf("acme", "new-name")
    } yield expect.all(response._1.status == Status.Ok, old == "private", renamed == "internal")
  }

  test("transferred, for a row with no GHE id: it is hidden under its old owner") {
    val _       = harness.repo("old-owner", "moved", "internal")
    val changes = Json.obj(
      "owner" -> Json.obj(
        "from" -> Json.obj("organization" -> Json.obj("login" -> "old-owner".asJson))
      )
    )
    deliver(event("transferred", repository("new-owner", "moved", "internal"), Some(changes))) *>
      visibilityOf("old-owner", "moved").map(recorded => expect(recorded == "private"))
  }

  test(
    "deleted hides the repository, whatever the delivery says its visibility was, with or without an id"
  ) {
    val _ = harness.repo("acme", "gone", "public")
    val _ = identified("acme", "gone-too", "public", 7001L)
    for {
      _      <- deliver(event("deleted", repository("acme", "gone", "public")))
      _      <- deliver(event("deleted", repository("acme", "gone-too", "public", 7001L)))
      byName <- visibilityOf("acme", "gone")
      byId   <- visibilityOf("acme", "gone-too")
    } yield expect.all(byName == "private", byId == "private")
  }

  // ---- rows that know their GHE id (ADR 0023) ----

  /** A row an upload has been to: it carries GHE's id for its repository. */
  private def identified(org: String, name: String, visibility: String, gheId: Long): RepoId = {
    val id = harness.repo(org, name, visibility)
    val _  = harness.database.withConnection(
      _.exec("UPDATE repo SET ghe_repo_id = ? WHERE id = ?", gheId, id.value)
    )
    id
  }

  private def named(gheId: Long): IO[(String, String)] =
    IO(
      harness.database.withConnection(
        _.queryOne(
          "SELECT ghe_org || '/' || ghe_name, visibility FROM repo WHERE ghe_repo_id = ?",
          gheId
        )(r => (r.getString(1), r.getString(2)))
      )
    )

  test("renamed: the row with that GHE id takes the new name, and keeps everything it has") {
    val row     = identified("acme", "lib-old", "internal", 7101L)
    val changes = Json.obj("repository" -> Json.obj("name" -> Json.obj("from" -> "lib-old".asJson)))
    for {
      response <-
        deliver(event("renamed", repository("acme", "lib-new", "internal", 7101L), Some(changes)))
      after  <- named(7101L)
      rowNow <- IO(
                  harness.database.withConnection(
                    _.queryOne("SELECT id FROM repo WHERE ghe_repo_id = 7101")(_.getLong(1))
                  )
                )
    } yield expect.all(
      response._1.status == Status.Ok,
      response._2.contains("""{"from":"acme/lib-old","to":"acme/lib-new"}"""),
      after == ("acme/lib-new", "internal"),
      rowNow == row.value
    )
  }

  test("transferred: the row follows its repository to the new owner") {
    val _       = identified("old-org", "service", "internal", 7201L)
    val changes = Json.obj(
      "owner" -> Json.obj(
        "from" -> Json.obj("organization" -> Json.obj("login" -> "old-org".asJson))
      )
    )
    deliver(
      event("transferred", repository("new-org", "service", "internal", 7201L), Some(changes))
    ) *>
      named(7201L).map(after => expect(after == ("new-org/service", "internal")))
  }

  test("any event carries the repository's current name, so a missed rename is caught up") {
    val _ = identified("acme", "missed-old", "internal", 7301L)
    deliver(event("edited", repository("acme", "missed-new", "private", 7301L))) *>
      named(7301L).map(after => expect(after == ("acme/missed-new", "private")))
  }

  test("a rename onto a name another row holds hides the row and leaves the other alone") {
    val _ = identified("acme", "wants-name", "internal", 7401L)
    val _ = identified("acme", "has-name", "internal", 7402L)
    for {
      response <- deliver(event("renamed", repository("acme", "has-name", "internal", 7401L)))
      mover    <- named(7401L)
      holder   <- named(7402L)
    } yield expect.all(
      response._1.status == Status.Ok,
      mover == ("acme/wants-name", "private"),
      holder == ("acme/has-name", "internal")
    )
  }

  test("a delivery about another repository never reaches a row by its name") {
    val _ = identified("acme", "same-name", "internal", 7501L)
    // GHE's 7502 is called `acme/same-name` now; Horizon's row of that name is still 7501.
    deliver(event("privatized", repository("acme", "same-name", "private", 7502L))) *>
      named(7501L).map(after => expect(after == ("acme/same-name", "internal")))
  }

  test("a delivery cannot put a private repository where someone else may read it") {
    val secret = identified("acme", "secret", "private", 7601L)
    // A delivery, forged with a stolen secret or replayed, renames the secret repository
    // onto a name the attacker has a repository under, GHE's 7699.
    val attacker                                                   = GheGrants(Set(GheRepoId(7699L)), Set("attacker/mine"))
    val owner                                                      = GheGrants(Set(GheRepoId(7601L)), Set("acme/secret"))
    def accessOf(grants: GheGrants, gheUser: Long): IO[RepoAccess] =
      harness.resources
        .map(
          _.copy(repoGrants = new RepoGrants[IO] {
            def readablePrivate(user: UserId, accessToken: String): IO[GheGrants] = IO.pure(grants)
          })(using IORuntime.global)
        )
        .use { resources =>
          for {
            bearer <- resources.pool.use { session =>
                        AppUsers.sql(session).upsert(gheUser, s"user-$gheUser").flatMap { userId =>
                          UserSessions
                            .sql(session, resources.sessionCipher)
                            .create(userId, "ghu_x", Nil, 1.hour)
                        }
                      }
            viewer <- runZio(
                        zio.ZIO.scoped(
                          ViewerLayer
                            .fromRequest(
                              Request[Task](Method.POST, Uri.unsafeFromString("/api/graphql"))
                                .putHeaders(
                                  Authorization(
                                    Credentials.Token(AuthScheme.Bearer, bearer.bearerValue)
                                  )
                                ),
                              resources
                            )
                            .build
                            .map(_.get[ViewerContext])
                        )
                      )
          } yield viewer.access
        }
    for {
      _           <- deliver(event("renamed", repository("attacker", "mine", "private", 7601L)))
      moved       <- named(7601L)
      forAttacker <- accessOf(attacker, 7691L)
      forOwner    <- accessOf(owner, 7692L)
    } yield expect.all(
      // The delivery did move the row's name: that much a delivery can do.
      moved == ("attacker/mine", "private"),
      // It did not move who is granted it: GHE's id for the repository decides that.
      !forAttacker.privateRepos.contains(secret),
      forOwner.privateRepos.contains(secret)
    )
  }

  private def snapshot(
      repo: RepoId,
      commit: Int,
      ref: String,
      kind: String = "branch_head"
  ): Long =
    harness.database.withConnection(
      Rows(_).snapshot(repo.value, commitSha = Rows.sha(commit), kind = kind, ref = ref)
    )

  private def statusOf(snapshot: Long): IO[String] =
    IO(
      harness.database.withConnection(
        _.queryOne("SELECT status FROM snapshot WHERE id = ?", snapshot)(_.getString(1))
      )
    )

  private def pullRequest(action: String, number: Int, repo: Json): ByteVector =
    bytes(
      Json
        .obj("action" -> action.asJson, "number" -> number.asJson, "repository" -> repo)
        .noSpaces
    )

  private def deleted(ref: String, refType: String, repo: Json): ByteVector =
    bytes(
      Json.obj("ref" -> ref.asJson, "ref_type" -> refType.asJson, "repository" -> repo).noSpaces
    )

  test("a closed pull request's snapshot is retired, and no other ref's (ADR 0028)") {
    val repo   = identified("acme", "pulls", "internal", 7801L)
    val main   = snapshot(repo, 2001, "refs/heads/main")
    val seven  = snapshot(repo, 2002, "refs/pull/7/merge")
    val eight  = snapshot(repo, 2003, "refs/pull/8/merge")
    val named  = repository("acme", "pulls", "internal", id = 7801L)
    val closed = pullRequest("closed", 7, named)
    for {
      opened     <- deliver(pullRequest("opened", 7, named), event = GheWebhook.PullRequestEvent)
      stillThere <- statusOf(seven)
      first      <- deliver(closed, event = GheWebhook.PullRequestEvent)
      replayed   <- deliver(closed, event = GheWebhook.PullRequestEvent)
      afterSeven <- statusOf(seven)
      afterEight <- statusOf(eight)
      afterMain  <- statusOf(main)
      unreadable <- deliver(
                      bytes("""{"action":"closed"}"""),
                      event = GheWebhook.PullRequestEvent
                    )
    } yield expect.all(
      opened._1.status == Status.NoContent,
      stillThere == "ready",
      first._1.status == Status.Ok,
      first._2.contains(""""retired":1"""),
      replayed._2.contains(""""retired":0"""),
      afterSeven == "superseded",
      afterEight == "ready",
      afterMain == "ready",
      unreadable._1.status == Status.BadRequest
    )
  }

  test("a deleted branch's snapshot is retired; the default branch's and a deleted tag's are not") {
    val repo                                            = identified("acme", "branches", "internal", 7802L)
    val main                                            = snapshot(repo, 2011, "refs/heads/main")
    val feature                                         = snapshot(repo, 2012, "refs/heads/feature/x")
    val other                                           = snapshot(repo, 2013, "refs/heads/other")
    val release                                         = snapshot(repo, 2014, "refs/tags/v1", kind = "release")
    val named                                           = repository("acme", "branches", "internal", id = 7802L)
    def delete(ref: String, refType: String = "branch") =
      deliver(deleted(ref, refType, named), event = GheWebhook.DeleteEvent)
    for {
      bare          <- delete("feature/x")
      full          <- delete("refs/heads/other")
      defaultBranch <- delete("main")
      tag           <- delete("v1", refType = "tag")
      statuses      <- List(feature, other, main, release).traverse(statusOf)
    } yield expect.all(
      bare._2.contains(""""retired":1"""),
      full._2.contains(""""retired":1"""),
      // Whatever a delivery says, the default branch's head is not its to take.
      defaultBranch._2.contains(""""retired":0"""),
      tag._1.status == Status.NoContent,
      statuses == List("superseded", "superseded", "ready", "ready")
    )
  }

  test("a finished ref reaches a row by name only while the row has no GHE id") {
    val legacy     = harness.repo("acme", "legacy", "internal")
    val legacyPull = snapshot(legacy, 2021, "refs/pull/3/merge")
    val known      = identified("acme", "known", "internal", 7803L)
    val knownPull  = snapshot(known, 2022, "refs/pull/3/merge")
    for {
      // No row has either id: each delivery can only be about a row known by name alone.
      byName <- deliver(
                  pullRequest("closed", 3, repository("acme", "legacy", "internal", id = 999101L)),
                  event = GheWebhook.PullRequestEvent
                )
      otherRepository <- deliver(
                           pullRequest(
                             "closed",
                             3,
                             repository("acme", "known", "internal", id = 999102L)
                           ),
                           event = GheWebhook.PullRequestEvent
                         )
      legacyStatus <- statusOf(legacyPull)
      knownStatus  <- statusOf(knownPull)
    } yield expect.all(
      byName._2.contains(""""retired":1"""),
      otherRepository._2.contains(""""retired":0"""),
      legacyStatus == "superseded",
      knownStatus == "ready"
    )
  }

  test("ping is answered, other events are acknowledged and ignored") {
    val _ = harness.repo("acme", "untouched", "internal")
    for {
      ping <-
        deliver(bytes("""{"zen":"Keep it logically awesome."}"""), event = GheWebhook.PingEvent)
      push <-
        deliver(event("privatized", repository("acme", "untouched", "private")), event = "push")
      recorded <- visibilityOf("acme", "untouched")
    } yield expect.all(
      ping._1.status == Status.Ok,
      push._1.status == Status.NoContent,
      recorded == "internal"
    )
  }

  test("a signed repository delivery Horizon cannot read is a 400, and an oversized one a 413") {
    for {
      notJson  <- deliver(bytes("not json"))
      notEvent <- deliver(bytes("""{"zen":"Keep it logically awesome."}"""))
      tooLarge <- deliver(ByteVector.fill(GheWebhookRoutes.MaxBodyBytes + 1)(0x20))
    } yield expect.all(
      notJson._1.status == Status.BadRequest,
      notEvent._1.status == Status.BadRequest,
      tooLarge._1.status == Status.PayloadTooLarge
    )
  }
}
