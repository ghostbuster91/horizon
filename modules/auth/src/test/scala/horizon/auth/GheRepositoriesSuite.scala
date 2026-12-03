package horizon.auth

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.headers.Authorization
import org.http4s.{AuthScheme, Credentials, HttpApp, Response, Status, Uri}
import weaver.SimpleIOSuite

/** `GET /user/repos`, stubbed at the HTTP layer like `GheOAuthSuite`: what is under test
  * is the request this sends and how it reads GHE's pages, not GHE.
  */
object GheRepositoriesSuite extends SimpleIOSuite {

  private val apiBase = Uri.unsafeFromString("https://ghe.example.com/api/v3")

  /** Each repository's GHE id is its number plus 1000. */
  private def page(numbers: Seq[Int]): Json =
    Json.arr(
      numbers.map(n =>
        Json.obj(
          "id"        -> (n + 1000).asJson,
          "full_name" -> s"Org/Repo-$n".asJson,
          "private"   -> true.asJson
        )
      )*
    )

  /** Serves `total` repositories named `org/repo-<n>`, `PageSize` to a page. */
  private def serving(total: Int, seen: Ref[IO, List[Uri]]): Client[IO] =
    Client.fromHttpApp(HttpApp[IO] { request =>
      val pageNo = request.uri.query.params.get("page").flatMap(_.toIntOption).getOrElse(1)
      val from   = (pageNo - 1) * GheRepositories.PageSize
      val names  = from until math.min(total, from + GheRepositories.PageSize)
      seen.update(_ :+ request.uri) *>
        (request.headers.get[Authorization] match {
          case Some(Authorization(Credentials.Token(AuthScheme.Bearer, "ghu_token"))) =>
            IO.pure(Response[IO](Status.Ok).withEntity(page(names)))
          case _ => IO.pure(Response[IO](Status.Unauthorized))
        })
    })

  test(
    "reads every page, asks for private repositories only, and keeps each id and lowercased name"
  ) {
    for {
      seen   <- Ref.of[IO, List[Uri]](Nil)
      grants <- GheRepositories.instance(serving(250, seen), apiBase).readablePrivate("ghu_token")
      uris   <- seen.get
    } yield expect.all(
      grants.names.size == 250,
      grants.names.contains("org/repo-0"),
      grants.names.contains("org/repo-249"),
      grants.ids.size == 250,
      grants.ids.contains(horizon.db.GheRepoId(1000L)),
      grants.ids.contains(horizon.db.GheRepoId(1249L)),
      uris.size == 3,
      uris.forall(_.path.renderString == "/api/v3/user/repos"),
      uris.forall(_.query.params.get("visibility").contains("private")),
      uris.forall(_.query.params.get("per_page").contains("100"))
    )
  }

  test("a full last page costs one more request, which comes back empty") {
    for {
      seen   <- Ref.of[IO, List[Uri]](Nil)
      grants <- GheRepositories.instance(serving(100, seen), apiBase).readablePrivate("ghu_token")
      uris   <- seen.get
    } yield expect.all(grants.ids.size == 100, uris.size == 2)
  }

  test("a token GHE rejects is an error, not an empty answer") {
    for {
      seen   <- Ref.of[IO, List[Uri]](Nil)
      result <-
        GheRepositories.instance(serving(5, seen), apiBase).readablePrivate("revoked").attempt
    } yield expect(result.isLeft)
  }

  pureTest("a row with a GHE id is granted by that id alone; one without, by its name") {
    val grants = GheGrants.of(List(horizon.db.GheRepoId(7L) -> "Acme/Widgets"))
    expect.all(
      grants.covers(Some(horizon.db.GheRepoId(7L)), "acme/renamed-since"),
      // The name matches, but the row is another repository: a new one under an old name,
      // or a row moved under a name the viewer can read.
      !grants.covers(Some(horizon.db.GheRepoId(8L)), "acme/widgets"),
      grants.covers(None, "acme/widgets"),
      grants.covers(None, "ACME/Widgets"),
      !grants.covers(None, "acme/other"),
      !GheGrants.none.covers(None, "acme/widgets")
    )
  }

  /** Serves `GET /repos/{owner}/{name}` for the one repository `acme/widgets`, to
    * `ghu_token` only, answering `body`.
    */
  private def describing(body: Json): Client[IO] =
    Client.fromHttpApp(HttpApp[IO] { request =>
      val visible = request.headers.get[Authorization].exists {
        case Authorization(Credentials.Token(AuthScheme.Bearer, "ghu_token")) => true
        case _                                                                => false
      }
      if request.uri.path.renderString != "/api/v3/repos/acme/widgets" then
        IO.pure(Response[IO](Status.NotFound))
      else if !visible then IO.pure(Response[IO](Status.NotFound))
      else IO.pure(Response[IO](Status.Ok).withEntity(body))
    })

  private def describe(body: Json, token: String = "ghu_token", name: String = "widgets") =
    GheRepositoryLookup.instance(describing(body), apiBase).describe(token, "acme", name)

  test("describe reads GHE's visibility, default branch and whether the token's owner may push") {
    val body = Json.obj(
      "id"             -> 1296269.asJson,
      "full_name"      -> "acme/widgets".asJson,
      "owner"          -> Json.obj("id" -> 9.asJson),
      "private"        -> true.asJson,
      "visibility"     -> "internal".asJson,
      "default_branch" -> "trunk".asJson,
      "permissions"    -> Json.obj("pull" -> true.asJson, "push" -> true.asJson)
    )
    describe(body).map(found =>
      expect(
        found == Some(
          GheRepository(
            horizon.db.GheRepoId(1296269L),
            "acme/widgets",
            horizon.db.Visibility.Internal,
            true,
            "trunk",
            GheAccountId(9L)
          )
        )
      )
    )
  }

  test("describe of a repository without permissions (an installation token) cannot push") {
    val body = Json.obj(
      "id"             -> 42.asJson,
      "full_name"      -> "acme/widgets".asJson,
      "owner"          -> Json.obj("id" -> 9.asJson),
      "private"        -> false.asJson,
      "visibility"     -> "public".asJson,
      "default_branch" -> "main".asJson
    )
    describe(body).map(found =>
      expect(
        found == Some(
          GheRepository(
            horizon.db.GheRepoId(42L),
            "acme/widgets",
            horizon.db.Visibility.Public,
            false,
            "main",
            GheAccountId(9L)
          )
        )
      )
    )
  }

  test("describe falls back to `private` when GHE does not report a visibility") {
    val body = Json.obj(
      "id"             -> 42.asJson,
      "full_name"      -> "acme/widgets".asJson,
      "owner"          -> Json.obj("id" -> 9.asJson),
      "private"        -> true.asJson,
      "default_branch" -> "main".asJson
    )
    describe(body).map(found =>
      expect(found.map(_.visibility) == Some(horizon.db.Visibility.Private))
    )
  }

  test("describe of a repository the token cannot see is None, not an error") {
    val body = Json.obj(
      "id"         -> 42.asJson,
      "full_name"  -> "acme/widgets".asJson,
      "visibility" -> "public".asJson
    )
    (describe(body, token = "other"), describe(body, name = "missing")).tupled.map {
      (hidden, missing) => expect(hidden.isEmpty && missing.isEmpty)
    }
  }

  test("describe of a visibility Horizon does not know is an error") {
    val body = Json.obj(
      "id"             -> 42.asJson,
      "full_name"      -> "acme/widgets".asJson,
      "visibility"     -> "secret".asJson,
      "default_branch" -> "main".asJson
    )
    describe(body).attempt.map(result => expect(result.isLeft))
  }

  test("describe of an answer without GHE's id for the repository is an error") {
    val body = Json.obj(
      "full_name"      -> "acme/widgets".asJson,
      "visibility"     -> "public".asJson,
      "default_branch" -> "main".asJson
    )
    describe(body).attempt.map(result => expect(result.isLeft))
  }

  test("describe of an answer without a default branch is an error") {
    val body = Json.obj(
      "id"         -> 42.asJson,
      "full_name"  -> "acme/widgets".asJson,
      "visibility" -> "public".asJson
    )
    describe(body).attempt.map(result => expect(result.isLeft))
  }

  test("describe rejects dot-segments and path separators without calling GHE") {
    val refusing = Client.fromHttpApp(HttpApp[IO](_ => IO.raiseError(RuntimeException("called"))))
    val lookup   = GheRepositoryLookup.instance(refusing, apiBase)
    for {
      parent <- lookup.describe("ghu_token", "..", "meta").attempt
      dot    <- lookup.describe("ghu_token", "acme", ".").attempt
      slash  <- lookup.describe("ghu_token", "acme/other", "widgets").attempt
    } yield expect.all(parent.isLeft, dot.isLeft, slash.isLeft)
  }
}
