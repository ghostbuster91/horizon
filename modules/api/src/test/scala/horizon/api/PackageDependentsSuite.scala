package horizon.api

import java.time.Instant

import caliban.{CalibanError, GraphQLRequest}
import cats.effect.IO
import weaver.SimpleIOSuite
import zio.{Runtime, Unsafe, ZEnvironment}

import horizon.auth.{AuthenticatedSession, UserId}
import horizon.db.{Rows, TestPostgres}
import horizon.scip.RepoId

/** `packageDependents` (ADR 0036) over a database of its own: its unknown count is over
  * every repository the viewer can see, so another suite's rows would change it.
  *
  * The data, all on `refs/heads/main` (every repository's default branch) unless said:
  *
  *   - `acme/old`: log4j-core 2.14.1, no scope
  *   - `acme/two`: log4j-core 2.14.1 in tests only and 2.17.1 shipped (two projects of one
  *     build)
  *   - `acme/new`: log4j-core 2.17.1
  *   - `acme/branch`: nothing on main; 2.14.1 on a feature branch only
  *   - `acme/secret`: private, 2.14.1
  *   - `acme/unlisted`: a main snapshot with no list
  *   - `acme/empty`: a main snapshot with an empty list
  */
object PackageDependentsSuite extends SimpleIOSuite {

  private val database = TestPostgres.migrated("api_dependents")
  private val harness  =
    new ApiHarness(database, horizon.objects.InMemoryObjectStore.unsafeCreate)

  private val Log4j = "maven/org.apache.logging.log4j/log4j-core"

  private val (secretRepo: Long) = database.withConnection { connection =>
    val rows                                                              = Rows(connection)
    val old214                                                            = rows.pkg(Log4j, "2.14.1")
    val new217                                                            = rows.pkg(Log4j, "2.17.1")
    val other                                                             = rows.pkg("maven/org.slf4j/slf4j-api", "2.0.9")
    def main(name: String, visibility: String = "internal"): (Long, Long) = {
      val repo = rows.repo("acme", name, visibility)
      (repo, rows.snapshot(repo, commitSha = Rows.sha(repo.toInt)))
    }
    val (_, old) = main("old")
    val (_, two) = main("two")
    val (_, nw)  = main("new")
    val branch   = rows.repo("acme", "branch")
    val onBranch =
      rows.snapshot(branch, commitSha = Rows.sha(900), ref = "refs/heads/feature")
    val (sec, sS) = main("secret", "private")
    val (_, _)    = main("unlisted")
    val (_, emp)  = main("empty")
    rows.dependsOn(old214, old)
    rows.dependsOn(other, old)
    rows.dependsOn(old214, two, "test")
    rows.dependsOn(new217, two, "compile")
    rows.dependsOn(new217, nw)
    rows.dependsOn(old214, onBranch)
    rows.dependsOn(old214, sS)
    rows.hasDependencyList(emp)
    sec
  }

  private def viewer(privateRepos: Set[Long] = Set.empty): ViewerContext =
    ViewerContext(
      RequestIdentity.Human(AuthenticatedSession(UserId(1L), "octocat", "token", Nil, Instant.MAX)),
      RepoAccess.signedIn(privateRepos.map(RepoId(_)))
    )

  private def execute(
      query: String,
      as: ViewerContext = viewer()
  ): IO[caliban.GraphQLResponse[CalibanError]] =
    harness.withEnv { env =>
      IO.fromFuture(IO(Unsafe.unsafe { implicit u =>
        Runtime.default.unsafe.runToFuture(
          GraphQLApi.build(env, Map.empty).flatMap { api =>
            zio.ZIO
              .fromEither(api.interpreterEither)
              .flatMap(
                _.provideEnvironment(ZEnvironment(as))
                  .executeRequest(GraphQLRequest(query = Some(query)))
              )
          }
        )
      }))
    }

  private def dependents(arguments: String, as: ViewerContext = viewer()): IO[String] =
    execute(
      s"""{ packageDependents($arguments) {
             nodes { repoOwner repoName ref resolved { version scope } }
             repositoryCount repositoriesWithoutDependencyList } }""",
      as
    ).map(_.toResponseValue.toString)

  test("one version: the default branches whose build resolves it, and nothing else") {
    dependents(s"""name: "$Log4j", version: "2.14.1"""").map { out =>
      expect(out.contains("\"repoName\":\"old\"")) and
        expect(out.contains("\"repoName\":\"two\"")) and
        expect(!out.contains("\"repoName\":\"new\"")) and
        // A feature branch is not what the repository ships (ADR 0027).
        expect(!out.contains("\"repoName\":\"branch\"")) and
        expect(!out.contains("\"repoName\":\"secret\"")) and
        expect(out.contains("\"repositoryCount\":2")) and
        // branch (no main snapshot at all) and unlisted; empty's list is known.
        expect(out.contains("\"repositoriesWithoutDependencyList\":2"))
    }
  }

  test("a range, in Maven's group:artifact naming, with the versions each build resolves") {
    dependents("""name: "org.apache.logging.log4j:log4j-core", atLeast: "2.0", below: "2.17.1"""")
      .map { out =>
        expect(out.contains("\"repositoryCount\":2")) and
          expect(
            out.contains(
              "\"repoName\":\"two\",\"ref\":\"refs/heads/main\"," +
                "\"resolved\":[{\"version\":\"2.14.1\",\"scope\":\"TEST\"}]"
            )
          )
      }
  }

  test("no version: every version") {
    dependents(s"""name: "$Log4j"""").map { out =>
      expect(out.contains("\"repositoryCount\":3")) and
        expect(
          out.contains(
            "\"resolved\":[{\"version\":\"2.14.1\",\"scope\":\"TEST\"}," +
              "{\"version\":\"2.17.1\",\"scope\":\"COMPILE\"}]"
          )
        ) and
        expect(
          out.contains(
            "\"repoName\":\"old\",\"ref\":\"refs/heads/main\"," +
              "\"resolved\":[{\"version\":\"2.14.1\",\"scope\":null}]"
          )
        )
    }
  }

  test("excluding test scope drops a build that only tests with it, never one with no scope") {
    dependents(s"""name: "$Log4j", version: "2.14.1", excludeScopes: [TEST]""").map { out =>
      expect(out.contains("\"repoName\":\"old\"")) and
        expect(!out.contains("\"repoName\":\"two\"")) and
        expect(out.contains("\"repositoryCount\":1"))
    }
  }

  test("a private repository counts only for a viewer GHE lets read it") {
    for {
      outsider <- dependents(s"""name: "$Log4j", version: "2.14.1"""")
      member   <- dependents(s"""name: "$Log4j", version: "2.14.1"""", viewer(Set(secretRepo)))
    } yield expect(outsider.contains("\"repositoryCount\":2")) and
      expect(member.contains("\"repositoryCount\":3")) and
      expect(member.contains("\"repoName\":\"secret\""))
  }

  test("an unknown package depends on nothing, and the unknown count still holds") {
    dependents("""name: "maven/org.example/nothing"""").map { out =>
      expect(out.contains("\"nodes\":[]")) and
        expect(out.contains("\"repositoryCount\":0")) and
        expect(out.contains("\"repositoriesWithoutDependencyList\":2"))
    }
  }

  test("pages follow the cursor") {
    for {
      first <- execute(
                 s"""{ packageDependents(name: "$Log4j", first: 2) {
                        nodes { repoName } pageInfo { hasNextPage endCursor } } }"""
               ).map(_.toResponseValue.toString)
      cursor = "\"endCursor\":\"([^\"]+)\"".r.findFirstMatchIn(first).map(_.group(1)).getOrElse("")
      rest  <- execute(
                s"""{ packageDependents(name: "$Log4j", first: 2, after: "$cursor") {
                       nodes { repoName } pageInfo { hasNextPage } } }"""
              ).map(_.toResponseValue.toString)
    } yield expect(first.contains("\"hasNextPage\":true")) and
      expect(rest.contains("\"hasNextPage\":false")) and
      expect("\"repoName\"".r.findAllMatchIn(first + rest).size == 3)
  }

  test("a version and a range together are refused") {
    execute(
      s"""{ packageDependents(name: "$Log4j", version: "1", below: "2") { repositoryCount } }"""
    )
      .map(response => expect(response.errors.nonEmpty))
  }

  pureTest("the version filter uses Maven ordering") {
    val all  = List("2.9.1", "2.14.1", "2.17.0", "2.17.1", "3.0.0-beta1")
    val args = PackageDependentsArgs(Log4j, None, Some("2.10"), Some("2.17.1"), None, None, None)
    expect.same(List("2.14.1", "2.17.0"), DependentsResolver.matching(all, args)) and
      expect.same(
        List("2.17.1"),
        DependentsResolver.matching(
          all,
          args.copy(version = Some("2.17.1.0"), atLeast = None, below = None)
        )
      )
  }

  pureTest("a package is named as a symbol names it, or as Maven does") {
    expect.same(Log4j, DependentsResolver.packageName("org.apache.logging.log4j:log4j-core")) and
      expect.same(Log4j, DependentsResolver.packageName(s" $Log4j ")) and
      expect.same("jdk", DependentsResolver.packageName("jdk"))
  }
}
