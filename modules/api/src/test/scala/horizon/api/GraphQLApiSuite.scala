package horizon.api

import java.time.Instant
import java.util.UUID

import scala.concurrent.duration.*

import caliban.{CalibanError, GraphQLRequest, InputValue, Value}
import cats.effect.IO
import org.http4s.{Method, Request, Status, Uri}
import weaver.SimpleIOSuite
import zio.interop.catz.*
import zio.{Runtime, Unsafe, ZEnvironment}

import horizon.api.http.{GraphQLRoutes, LoginRoutes, ViewerLayer}
import horizon.auth.{AppUsers, AuthenticatedSession, UserId, UserSessions}
import horizon.db.{Jdbc, Rows, TestPostgres}

import Jdbc.*

/** The schema builds and renders what spec §6 describes, and the operational rules around
  * it (spec §6: "query complexity and depth limits," "persisted queries for the frontend;
  * ad-hoc queries only for authenticated humans") actually hold — exercised against the
  * real interpreter `horizon.api.Main` serves, not a re-implementation of the wrappers'
  * logic.
  */
object GraphQLApiSuite extends SimpleIOSuite {

  private val database        = TestPostgres.migrated("api_graphql")
  private val inMemoryObjects = horizon.objects.InMemoryObjectStore.unsafeCreate
  private val harness         = new ApiHarness(database, inMemoryObjects)

  private val human = ViewerContext(
    RequestIdentity.Human(
      AuthenticatedSession(UserId(1L), "octocat", "token", Nil, Instant.MAX)
    ),
    RepoAccess.signedIn(Set.empty)
  )
  private val anonymous  = ViewerContext(RequestIdentity.Anonymous, RepoAccess.publicOnly)
  private val fakeBearer =
    ViewerContext(RequestIdentity.Bearer("not-a-valid-token"), RepoAccess.publicOnly)

  private def runZio[A](task: zio.Task[A]): IO[A] =
    IO.fromFuture(IO(Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))))

  private def executeRequest(
      request: GraphQLRequest,
      viewer: ViewerContext,
      persistedQueries: Map[String, String] = Map.empty
  ): IO[caliban.GraphQLResponse[CalibanError]] =
    harness.withEnv { env =>
      runZio {
        GraphQLApi.build(env, persistedQueries).flatMap { api =>
          zio.ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
            interpreter
              .provideEnvironment(ZEnvironment(viewer))
              .executeRequest(request)
          }
        }
      }
    }

  private def execute(
      query: String,
      viewer: ViewerContext
  ): IO[caliban.GraphQLResponse[CalibanError]] =
    executeRequest(GraphQLRequest(query = Some(query)), viewer)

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

  test("an anonymous caller cannot bypass adHocGate with a persistedQuery extension") {
    val request = GraphQLRequest(
      query = Some("{ viewer { login } }"),
      extensions = Some(
        Map(
          "persistedQuery" -> InputValue.ObjectValue(
            Map(
              "version"    -> Value.IntValue(1),
              "sha256Hash" -> Value.StringValue("arbitrary-hash")
            )
          )
        )
      )
    )
    executeRequest(request, anonymous).map(response => expect(response.errors.nonEmpty))
  }

  test("a pre-registered hash-only persisted query works without exposing dynamic registration") {
    val knownHash = "known-viewer-hash"
    val persisted = Map(knownHash -> "{ viewer { login } }")
    val lookup    = GraphQLRequest(
      query = None,
      extensions = Some(
        Map(
          "persistedQuery" -> InputValue.ObjectValue(
            Map(
              "version"    -> Value.IntValue(1),
              "sha256Hash" -> Value.StringValue(knownHash)
            )
          )
        )
      )
    )
    val unknown = GraphQLRequest(
      query = None,
      extensions = Some(
        Map(
          "persistedQuery" -> InputValue.ObjectValue(
            Map(
              "version"    -> Value.IntValue(1),
              "sha256Hash" -> Value.StringValue("never-registered")
            )
          )
        )
      )
    )
    for {
      ok   <- executeRequest(lookup, anonymous, persisted)
      miss <- executeRequest(unknown, anonymous, persisted)
    } yield expect(ok.errors.isEmpty) and expect(miss.errors.nonEmpty)
  }

  test("an unvalidated bearer token cannot run ad-hoc navigation queries") {
    execute("{ repositories(first: 10) { nodes { name } } }", fakeBearer).map(response =>
      expect(response.errors.nonEmpty)
    )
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

  test("unauthorized createIndexUpload cannot overwrite an existing private repo's visibility") {
    val repoId   = harness.repo("secret-org", "locked-repo", "private")
    val mutation =
      s"""mutation {
         |  createIndexUpload(input: {
         |    repo: {
         |      org: "secret-org",
         |      name: "locked-repo",
         |      defaultBranch: "main"
         |    },
         |    gheToken: "ghe-token-for-a-public-answer",
         |    commitSha: "${Rows.sha(99)}",
         |    ref: "refs/heads/main",
         |    kind: BRANCH_HEAD,
         |    sizeBytes: 100,
         |    toolName: "scip-java"
         |  }) { uploadId }
         |}""".stripMargin

    for {
      byHuman  <- execute(mutation, human)
      byBearer <- execute(mutation, fakeBearer)
      vis      <-
        IO {
          database.withConnection(
            _.queryOne("SELECT visibility FROM repo WHERE id = ?", repoId.value)(_.getString(1))
          )
        }
    } yield expect(byHuman.errors.nonEmpty) and
      expect(byBearer.errors.nonEmpty) and
      expect.same("private", vis)
  }

  test("ingestJob hides private jobs, non-ready snapshots, and refuses anonymous callers") {
    val (privateJobId, publicIngestingJobId) = database.withConnection { connection =>
      val rows       = Rows(connection)
      val privRepo   = rows.repo("priv-jobs", "secret", "private")
      val privSnap   = rows.snapshot(privRepo, commitSha = Rows.sha(201), status = "ready")
      val privUpload = UUID.randomUUID()
      val _          = connection.exec(
        """INSERT INTO index_upload
             (id, repo_id, commit_sha, ref, kind, tool_name, size_bytes, object_key, state, expires_at)
           VALUES (?, ?, ?, 'refs/heads/main', 'branch_head', 'scip-java', 10, 'uploads/expiring/p', 'finalized', now() + interval '1 hour')""",
        privUpload,
        privRepo,
        Rows.sha(201)
      )
      val privJob = connection.insertId(
        "INSERT INTO ingest_job (upload_id, snapshot_id, status) VALUES (?, ?, 'ready') RETURNING id",
        privUpload,
        privSnap
      )

      val pubRepo   = rows.repo("pub-jobs", "open", "public")
      val pubSnap   = rows.snapshot(pubRepo, commitSha = Rows.sha(202), status = "ingesting")
      val pubUpload = UUID.randomUUID()
      val _         = connection.exec(
        """INSERT INTO index_upload
             (id, repo_id, commit_sha, ref, kind, tool_name, size_bytes, object_key, state, expires_at)
           VALUES (?, ?, ?, 'refs/heads/main', 'branch_head', 'scip-java', 10, 'uploads/expiring/o', 'finalized', now() + interval '1 hour')""",
        pubUpload,
        pubRepo,
        Rows.sha(202)
      )
      val pubJob = connection.insertId(
        "INSERT INTO ingest_job (upload_id, snapshot_id, status) VALUES (?, ?, 'running') RETURNING id",
        pubUpload,
        pubSnap
      )
      (privJob, pubJob)
    }

    val privQuery = s"""{ ingestJob(id: "$privateJobId") { id status snapshot { commitSha } } }"""
    val pubQuery  =
      s"""{ ingestJob(id: "$publicIngestingJobId") { id status snapshot { commitSha } } }"""

    for {
      privForHuman <- execute(privQuery, human)
      pubForHuman  <- execute(pubQuery, human)
      privForCi    <- execute(privQuery, fakeBearer)
    } yield {
      val privRendered   = privForHuman.toResponseValue.toString
      val pubRendered    = pubForHuman.toResponseValue.toString
      val privCiRendered = privForCi.toResponseValue.toString
      expect(privForHuman.errors.isEmpty) and
        expect(privRendered.contains("\"ingestJob\":null")) and
        expect(pubForHuman.errors.isEmpty) and
        expect(pubRendered.contains("\"snapshot\":null")) and
        expect(privForCi.errors.isEmpty) and
        expect(privCiRendered.contains("\"ingestJob\":null"))
    }
  }

  test("searchSymbols, symbol(text), and unprovidedPackages never leak private repos") {
    val privateSym =
      "scip-java maven maven/com.secret/vault 1.0.0 com/secret/TopSecretVault#"
    val publicSym =
      "scip-java maven maven/com.open/publiclib 1.0.0 com/open/PublicWidget#"

    database.withConnection { connection =>
      val rows    = Rows(connection)
      val priv    = rows.repo("leak-org", "priv-repo", "private")
      val pub     = rows.repo("leak-org", "pub-repo", "public")
      val privS   = rows.snapshot(priv, commitSha = Rows.sha(301), status = "ready")
      val pubS    = rows.snapshot(pub, commitSha = Rows.sha(302), status = "ready")
      val privDoc = rows.document(privS, "Vault.java")
      val pubDoc  = rows.document(pubS, "Widget.java")
      val privId  = rows.symbol(privateSym, priv)
      val pubId   = rows.symbol(publicSym, pub)
      rows.definition(privId, privS, privDoc)
      rows.definition(pubId, pubS, pubDoc)
      val privOnlyPkg = rows.pkg("maven/com.secret/private-dep", "1.0.0")
      val sharedPkg   = rows.pkg("maven/com.open/unprovided-dep", "2.0.0")
      rows.consumes(privOnlyPkg, privS)
      rows.consumes(sharedPkg, privS)
      rows.consumes(sharedPkg, pubS)
    }

    for {
      searchPriv <-
        execute(
          """{ searchSymbols(query: "TopSecretVault", first: 10) { nodes { text } } }""",
          human
        )
      searchPub <-
        execute("""{ searchSymbols(query: "PublicWidget", first: 10) { nodes { text } } }""", human)
      symPriv <- execute(s"""{ symbol(text: "$privateSym") { text displayName } }""", human)
      symPub  <- execute(s"""{ symbol(text: "$publicSym") { text displayName } }""", human)
      unprov  <-
        execute(
          """{ unprovidedPackages(first: 50) { nodes { package { name version } consumerRepos } } }""",
          human
        )
    } yield {
      val unprovStr = unprov.toResponseValue.toString
      expect(!searchPriv.toResponseValue.toString.contains("TopSecretVault")) and
        expect(searchPub.toResponseValue.toString.contains("PublicWidget")) and
        expect(symPriv.toResponseValue.toString.contains("\"symbol\":null")) and
        expect(symPub.toResponseValue.toString.contains("PublicWidget")) and
        expect(!unprovStr.contains("private-dep")) and
        expect(unprovStr.contains("unprovided-dep")) and
        expect(unprovStr.contains("\"consumerRepos\":1"))
    }
  }

  test("searchSymbols finds what nothing defines when asked, through a readable caller only") {
    def lib(version: String, name: String): String =
      s"scip-java maven maven/com.thirdparty/lib $version com/thirdparty/$name#"
    val unpackaged = "scip-java maven . . unpackaged/NowhereGhost#"

    database.withConnection { connection =>
      val rows                                 = Rows(connection)
      val priv                                 = rows.repo("undefined-org", "priv-caller", "private")
      val pub                                  = rows.repo("undefined-org", "pub-caller", "public")
      val privS                                = rows.snapshot(priv, commitSha = Rows.sha(311), status = "ready")
      val pubS                                 = rows.snapshot(pub, commitSha = Rows.sha(312), status = "ready")
      val privDoc                              = rows.document(privS, "Hidden.java")
      val pubDoc                               = rows.document(pubS, "Caller.java")
      def calledFromPublic(text: String): Unit =
        rows.posting(rows.symbol(text, pub), pubDoc, pubS, pub)
      calledFromPublic(lib("1.0.0", "NowhereGadget"))
      calledFromPublic(lib("1.0.0", "NowhereVersioned"))
      calledFromPublic(lib("2.0.0", "NowhereVersioned"))
      calledFromPublic(lib("2.0.0", "NowherePartly"))
      calledFromPublic(unpackaged)
      rows.definition(rows.symbol(lib("1.0.0", "NowherePartly"), pub), pubS, pubDoc)
      rows.posting(rows.symbol(lib("1.0.0", "NowhereSecret"), priv), privDoc, privS, priv)
    }

    def texts(response: caliban.GraphQLResponse[CalibanError]): List[String] =
      "\"text\":\"([^\"]*)\"".r
        .findAllMatchIn(response.toResponseValue.toString)
        .map(_.group(1))
        .toList
    def search(name: String, arguments: String): IO[List[String]] =
      execute(s"""{ searchSymbols(query: "$name"$arguments) { nodes { text } } }""", human)
        .map(texts)
    val asked = ", includeUndefined: true"

    for {
      unasked <- search("NowhereGadget", "")
      gadget  <- search("NowhereGadget", asked)
      located <-
        execute(
          s"""{ searchSymbols(query: "NowhereGadget"$asked) { nodes { definition { path } } } }""",
          human
        )
      versioned <- search("NowhereVersioned", asked)
      partly    <- search("NowherePartly", asked)
      ghost     <- search("NowhereGhost", asked)
      secret    <- search("NowhereSecret", asked)
    } yield expect.all(
      // The editor's shipped query passes no argument and shows only what has a location.
      unasked == Nil,
      gadget == List(lib("1.0.0", "NowhereGadget")),
      located.toResponseValue.toString.contains("\"definition\":null"),
      // One hit for the symbol, not one per version its callers pin: the references are
      // the same either way (spec §2).
      versioned == List(lib("2.0.0", "NowhereVersioned")),
      // The version that is defined answers for the one that is not.
      partly == List(lib("1.0.0", "NowherePartly")),
      // No package, so no string to look it up by, and no definition to name it by place.
      ghost == Nil,
      // Referenced only where this viewer cannot read (spec §5).
      secret == Nil
    )
  }

  test(
    "LoginRoutes enforces OAuth CSRF state cookie, handles callback errors, and revokes on POST /logout"
  ) {
    harness.withResources { resources =>
      val routes = LoginRoutes.routes(resources).orNotFound
      for {
        loginResp <-
          runZio(routes.run(Request[zio.Task](Method.GET, Uri.unsafeFromString("/login"))))
        stateCookie        = loginResp.cookies.find(_.name == LoginRoutes.OAuthStateCookieName)
        missingCookieResp <- runZio(
                               routes.run(
                                 Request[zio.Task](
                                   Method.GET,
                                   Uri.unsafeFromString("/callback?state=abc&code=123")
                                 )
                               )
                             )
        errorResp <- runZio(
                       routes.run(
                         Request[zio.Task](
                           Method.GET,
                           Uri.unsafeFromString("/callback?error=access_denied")
                         )
                       )
                     )
        token <- resources.pool.use { session =>
                   for {
                     userId <- AppUsers.sql(session).upsert(9999L, "logout-tester")
                     tok    <- UserSessions
                              .sql(session, resources.sessionCipher)
                              .create(userId, "ghe-tok", List("read:user"), 1.hour)
                   } yield tok
                 }
        logoutResp <- runZio(
                        routes.run(
                          Request[zio.Task](Method.POST, Uri.unsafeFromString("/logout"))
                            .addCookie(ViewerLayer.SessionCookieName, token.cookieValue)
                        )
                      )
        afterLogout <- resources.pool.use(session =>
                         UserSessions
                           .sql(session, resources.sessionCipher)
                           .authenticate(token.cookieValue)
                       )
      } yield expect(loginResp.status == Status.TemporaryRedirect) and
        expect(stateCookie.exists(c => c.httpOnly && c.secure && c.content.nonEmpty)) and
        expect(missingCookieResp.status == Status.Forbidden) and
        expect(errorResp.status == Status.Forbidden) and
        expect(logoutResp.status == Status.NoContent) and
        expect(afterLogout.isEmpty)
    }
  }

  test("GraphiQL redirects unauthenticated visitors to /login") {
    harness.withResources { resources =>
      runZio {
        val env = Env.live(resources)
        GraphQLRoutes.build(resources, env, GraphQLRoutes.DefaultApiPath).flatMap { mounted =>
          mounted.graphiql.orNotFound.run(
            Request[zio.Task](Method.GET, Uri.unsafeFromString("/"))
          )
        }
      }.map(resp => expect(resp.status == Status.TemporaryRedirect))
    }
  }
}
