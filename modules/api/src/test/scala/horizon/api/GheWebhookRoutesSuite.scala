package horizon.api

import java.time.Instant

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import io.circe.Json
import io.circe.syntax.*
import org.http4s.{Header, Headers, Method, Request, Response, Status, Uri}
import org.typelevel.ci.CIString
import scodec.bits.ByteVector
import weaver.SimpleIOSuite
import zio.interop.catz.*
import zio.{Runtime, Task, Unsafe}

import horizon.api.http.GheWebhookRoutes
import horizon.auth.{AuthenticatedSession, GheWebhook, UserId}
import horizon.db.Jdbc.*

/** `POST /webhooks/ghe` (ADR 0021), against a real database: only GHE's deliveries are
  * acted on, and one can hide a repository but never expose it.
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

  private def repository(owner: String, name: String, visibility: String): Json =
    Json.obj(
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
      response._2 == """{"hidden":[]}""",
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

  test("renamed hides the old name and tightens the new one if Horizon has it") {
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

  test("transferred hides the repository under its old owner") {
    val _       = harness.repo("old-owner", "moved", "internal")
    val changes = Json.obj(
      "owner" -> Json.obj(
        "from" -> Json.obj("organization" -> Json.obj("login" -> "old-owner".asJson))
      )
    )
    deliver(event("transferred", repository("new-owner", "moved", "internal"), Some(changes))) *>
      visibilityOf("old-owner", "moved").map(recorded => expect(recorded == "private"))
  }

  test("deleted hides the repository, whatever the delivery says its visibility was") {
    val _ = harness.repo("acme", "gone", "public")
    deliver(event("deleted", repository("acme", "gone", "public"))) *>
      visibilityOf("acme", "gone").map(recorded => expect(recorded == "private"))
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
