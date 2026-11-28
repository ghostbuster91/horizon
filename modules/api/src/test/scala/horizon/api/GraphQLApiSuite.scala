package horizon.api

import caliban.{CalibanError, GraphQLRequest}
import cats.effect.IO
import cats.effect.unsafe.IORuntime
import weaver.SimpleIOSuite
import zio.{Runtime, Unsafe, ZEnvironment}

import horizon.auth.{AuthenticatedSession, UserId}
import horizon.db.TestPostgres

/** The schema builds and renders what spec §6 describes, and the operational rules around
  * it (spec §6: "query complexity and depth limits," "persisted queries for the frontend;
  * ad-hoc queries only for authenticated humans") actually hold — exercised against the
  * real interpreter `horizon.api.Main` serves, not a re-implementation of the wrappers'
  * logic.
  */
object GraphQLApiSuite extends SimpleIOSuite {

  private given IORuntime = IORuntime.global

  private val database        = TestPostgres.migrated("api_graphql")
  private val inMemoryObjects = horizon.objects.InMemoryObjectStore.create.unsafeRunSync()
  private val harness         = new ApiHarness(database, inMemoryObjects)

  private val human = ViewerContext(
    RequestIdentity.Human(
      AuthenticatedSession(UserId(1L), "octocat", "token", Nil, java.time.Instant.MAX)
    )
  )
  private val anonymous = ViewerContext(RequestIdentity.Anonymous)

  private def runZio[A](task: zio.Task[A]): IO[A] =
    IO.fromFuture(IO(Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))))

  private def execute(
      query: String,
      viewer: ViewerContext
  ): IO[caliban.GraphQLResponse[CalibanError]] =
    harness.withEnv { env =>
      runZio {
        GraphQLApi.build(env).flatMap { api =>
          zio.ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
            interpreter
              .provideEnvironment(ZEnvironment(viewer))
              .executeRequest(GraphQLRequest(query = Some(query)))
          }
        }
      }
    }

  test("the schema renders spec §6's core navigation types") {
    harness
      .withEnv(env => runZio(GraphQLApi.build(env).map(_.render)))
      .map { rendered =>
        expect.all(
          rendered.contains("type Repository"),
          rendered.contains("type Snapshot"),
          rendered.contains("type Document"),
          rendered.contains("type Symbol"),
          rendered.contains("type Query"),
          rendered.contains("type Mutation")
        )
      }
  }

  test("an ad-hoc query from an authenticated human succeeds") {
    execute("{ viewer { login } }", human).map(response =>
      expect(response.errors.isEmpty) and expect(
        response.toResponseValue.toString.contains("octocat")
      )
    )
  }

  test("an ad-hoc query from an anonymous caller is rejected") {
    execute("{ viewer { login } }", anonymous).map(response => expect(response.errors.nonEmpty))
  }

  test("a query with too many fields is rejected by maxFields") {
    val aliases =
      (0 until GraphQLApi.MaxFields + 50).map(i => s"a$i: viewer { login }").mkString(" ")
    execute(s"{ $aliases }", human).map(response => expect(response.errors.nonEmpty))
  }

  test("repositories() never returns a private repo") {
    val _ = harness.repo("acme", "public-repo", "public")
    val _ = harness.repo("acme", "private-repo", "private")
    execute("{ repositories(first: 10) { nodes { name } } }", human).map { response =>
      val rendered = response.toResponseValue.toString
      expect(rendered.contains("public-repo")) and expect(!rendered.contains("private-repo"))
    }
  }
}
