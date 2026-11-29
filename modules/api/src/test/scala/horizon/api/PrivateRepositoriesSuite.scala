package horizon.api

import java.time.Instant

import scala.concurrent.duration.*

import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Ref}
import io.circe.Json
import org.http4s.headers.Authorization
import org.http4s.{AuthScheme, Credentials, Method, Request, Uri}
import weaver.SimpleIOSuite
import zio.{Runtime, Task, Unsafe}

import horizon.api.http.ViewerLayer
import horizon.auth.{AppUsers, AuthenticatedSession, RepoGrants, UserId, UserSessions}
import horizon.db.{Rows, TestPostgres}
import horizon.scip.RepoId

/** Spec §5's private repositories: a viewer sees one exactly when GHE grants it to them,
  * everywhere a repository can surface — by name, in listings, in symbol search, as a
  * definition, and in reference counts.
  */
object PrivateRepositoriesSuite extends SimpleIOSuite {

  private given IORuntime = IORuntime.global

  private val libApi = "scip-java maven maven/com.acme/lib 1.0.0 com/acme/Api#"
  private val hidden = "scip-java maven maven/com.acme/secret 1.0.0 com/acme/Hidden#"

  private val harness = new ApiHarness(
    TestPostgres.migrated("api_private_repos"),
    horizon.objects.InMemoryObjectStore.create.unsafeRunSync()
  )

  /** A public library referenced once from itself and three times from `Acme/Secret`,
    * which also defines a symbol of its own. Spelled in mixed case, as uploads may.
    */
  private val (publicRepo, secretRepo, otherSecretRepo) = harness.database.withConnection { conn =>
    val rows   = Rows(conn)
    val lib    = rows.repo("acme", "lib", "public")
    val secret = rows.repo("Acme", "Secret", "private")
    val other  = rows.repo("acme", "other-secret", "private")

    val libSnap    = rows.snapshot(lib, commitSha = Rows.sha(1))
    val secretSnap = rows.snapshot(secret, commitSha = Rows.sha(2))
    val libDoc     = rows.document(libSnap, "Api.java")
    val secretDoc  = rows.document(secretSnap, "Hidden.java")

    val apiId    = rows.symbol(libApi, lib)
    val hiddenId = rows.symbol(hidden, secret)
    rows.definition(apiId, libSnap, libDoc)
    rows.definition(hiddenId, secretSnap, secretDoc)
    rows.posting(apiId, libDoc, libSnap, lib, refCount = 1, hasDefinition = true)
    rows.posting(apiId, secretDoc, secretSnap, secret, refCount = 3)
    (RepoId(lib), RepoId(secret), RepoId(other))
  }

  private def human(access: RepoAccess): ViewerContext =
    ViewerContext(
      RequestIdentity.Human(AuthenticatedSession(UserId(1L), "octocat", "t", Nil, Instant.MAX)),
      access
    )

  private val granted   = human(RepoAccess(Set(secretRepo)))
  private val ungranted = human(RepoAccess.publicOnly)

  private def runZio[A](task: zio.Task[A]): IO[A] =
    IO.fromFuture(IO(Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))))

  private def query(viewer: ViewerContext, text: String): IO[Json] =
    harness.withEnv(env => CrossRepoIngest.graphql[Json](env, viewer, text))

  private def at(json: Json, path: String*): Json =
    path.foldLeft(json)((j, field) => j.hcursor.downField(field).focus.getOrElse(Json.Null))

  private val Navigation: String =
    s"""{
       |  byName: repository(owner: "acme", name: "secret") { name visibility }
       |  repositories(first: 10) { nodes { name } }
       |  searchSymbols(query: "Hidden") { nodes { text } }
       |  hidden: symbol(text: "$hidden") { definition { repoName path } }
       |  api: symbol(text: "$libApi") { references(first: 10) { totalCount groups { repoName count } } }
       |}""".stripMargin

  test("a viewer GHE grants the private repository sees it everywhere") {
    query(granted, Navigation).map { json =>
      expect.all(
        at(json, "byName", "visibility") == Json.fromString("PRIVATE"),
        at(json, "repositories", "nodes").asArray.exists(_.size == 2),
        at(json, "searchSymbols", "nodes").asArray.exists(_.size == 1),
        at(json, "hidden", "definition", "path") == Json.fromString("Hidden.java"),
        at(json, "api", "references", "totalCount") == Json.fromInt(4),
        at(json, "api", "references", "groups").asArray.exists(_.size == 2)
      )
    }
  }

  test("a viewer without the grant sees no trace of it, counts included") {
    query(ungranted, Navigation).map { json =>
      expect.all(
        at(json, "byName").isNull,
        at(json, "repositories", "nodes").asArray.exists(_.size == 1),
        at(json, "searchSymbols", "nodes").asArray.exists(_.isEmpty),
        at(json, "hidden").isNull,
        at(json, "api", "references", "totalCount") == Json.fromInt(1),
        at(json, "api", "references", "groups").asArray.exists(_.size == 1)
      )
    }
  }

  // ---- ViewerLayer: GHE's grants turned into RepoAccess ----

  private final class Grants(answer: Set[String], calls: Ref[IO, Int]) extends RepoGrants[IO] {
    def readablePrivate(user: UserId, accessToken: String): IO[Set[String]] =
      calls.update(_ + 1).as(answer)
  }

  private def viewerFor(resources: AppResources, bearer: String): IO[ViewerContext] =
    runZio(
      zio.ZIO.scoped(
        ViewerLayer
          .fromRequest(
            Request[Task](Method.POST, Uri.unsafeFromString("/api/graphql"))
              .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, bearer))),
            resources
          )
          .build
          .map(_.get[ViewerContext])
      )
    )

  private def signIn(resources: AppResources, gheId: Long): IO[String] =
    resources.pool
      .use { session =>
        AppUsers.sql(session).upsert(gheId, s"user-$gheId").flatMap { userId =>
          UserSessions.sql(session, resources.sessionCipher).create(userId, "ghu_x", Nil, 1.day)
        }
      }
      .map(_.bearerValue)

  test("a human's access is GHE's grants intersected with Horizon's private repositories") {
    for {
      calls  <- Ref.of[IO, Int](0)
      grants  = Grants(Set("acme/secret", "acme/not-indexed"), calls)
      viewer <- harness.resources.map(_.copy(repoGrants = grants)(using IORuntime.global)).use {
                  resources => signIn(resources, 4242L).flatMap(viewerFor(resources, _))
                }
      count <- calls.get
    } yield expect.all(
      viewer.access == RepoAccess(Set(secretRepo)),
      !viewer.access.privateRepos.contains(otherSecretRepo),
      !viewer.access.privateRepos.contains(publicRepo),
      count == 1
    )
  }

  test("a CI bearer gets no private repositories, and GHE is not asked") {
    for {
      calls  <- Ref.of[IO, Int](0)
      viewer <-
        harness.resources
          .map(_.copy(repoGrants = Grants(Set("acme/secret"), calls))(using IORuntime.global))
          .use(viewerFor(_, "an-upload-token"))
      count <- calls.get
    } yield expect.all(viewer.access == RepoAccess.publicOnly, count == 0)
  }

  test("with no private repository indexed, GHE is not asked") {
    val empty = new ApiHarness(
      TestPostgres.migrated("api_private_repos_none"),
      horizon.objects.InMemoryObjectStore.create.unsafeRunSync()
    )
    for {
      calls  <- Ref.of[IO, Int](0)
      viewer <-
        empty.resources
          .map(_.copy(repoGrants = Grants(Set("acme/secret"), calls))(using IORuntime.global))
          .use(resources => signIn(resources, 4343L).flatMap(viewerFor(resources, _)))
      count <- calls.get
    } yield expect.all(
      viewer.identity.isInstanceOf[RequestIdentity.Human],
      viewer.access == RepoAccess.publicOnly,
      count == 0
    )
  }
}
