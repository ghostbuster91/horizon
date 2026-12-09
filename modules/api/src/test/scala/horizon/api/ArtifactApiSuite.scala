package horizon.api

import java.net.URI
import java.time.Instant

import caliban.GraphQLRequest
import cats.effect.IO
import cats.syntax.all.*
import io.circe.{ACursor, Decoder, Json}
import scodec.bits.ByteVector
import weaver.SimpleIOSuite
import zio.{ZEnvironment, ZIO}

import horizon.api.CrossRepoIngest.runZio
import horizon.auth.{AuthenticatedSession, UploadTokens, UserId}
import horizon.db.Jdbc.*
import horizon.db.{Rows, TestPostgres}
import horizon.objects.InMemoryObjectStore
import horizon.scip.RepoId

/** ADR 0037 at the GraphQL boundary: an admin's list and approval, and an indexer's claim,
  * upload and report. Who may call which is the thing under test; the queue's own rules
  * are `ArtifactIndexingSuite`'s.
  */
object ArtifactApiSuite extends SimpleIOSuite {

  private val Sha = "a" * 40

  private def human(login: String): ViewerContext =
    ViewerContext(
      RequestIdentity.Human(AuthenticatedSession(UserId(1L), login, "token", Nil, Instant.MAX)),
      RepoAccess.signedIn(Set.empty)
    )

  private val admin     = human("Octocat")
  private val stranger  = human("mallory")
  private val anonymous = ViewerContext(RequestIdentity.Anonymous, RepoAccess.publicOnly)

  private def bearer(token: String): ViewerContext =
    ViewerContext(RequestIdentity.Bearer(token), RepoAccess.publicOnly)

  /** A database where a private repository uses guava 33.0.0-jre and junit 4.13.2. */
  private def harness(name: String): ApiHarness = {
    val created = new ApiHarness(
      TestPostgres.migrated(name),
      InMemoryObjectStore.unsafeCreate,
      // Configuration lower-cases the logins; GHE's own spelling of one is not ours to fix.
      admins = Set("octocat")
    )
    created.database.withConnection { connection =>
      val rows     = Rows(connection)
      val snapshot = rows.snapshot(rows.repo("acme", "secret-service", "private"))
      rows.consumes(rows.pkg("maven/com.google.guava/guava", "33.0.0-jre"), snapshot)
      rows.consumes(rows.pkg("maven/junit/junit", "4.13.2"), snapshot)
      rows.consumes(rows.pkg("jdk", "21"), snapshot)
    }
    created
  }

  private val Unindexed: String =
    """{ unindexedArtifacts { groupId artifactId baseArtifactId approved approvedBy consumerRepos
      |    versions { version state detail } } }""".stripMargin

  private def approve(group: String, artifact: String): String =
    s"""mutation { approveArtifact(groupId: "$group", artifactId: "$artifact") }"""

  private val Claim: String =
    "mutation { claimArtifactIndex { claimId groupId artifactId version attempt } }"

  private def createUpload(claimId: String, sizeBytes: Int): String =
    s"""mutation { createArtifactIndexUpload(input: {
       |  claimId: "$claimId", commitSha: "$Sha", sizeBytes: $sizeBytes
       |}) { uploadId presignedPutUrl } }""".stripMargin

  private def finalizeUpload(claimId: String): String =
    s"""mutation { finalizeArtifactIndexUpload(claimId: "$claimId") { ingestJobId } }"""

  test("only an admin sees the list or approves, and a bearer cannot ask at all") {
    val api = harness("artifact_api_admin")
    api.withEnv { env =>
      for {
        asStranger  <- run(env, stranger, Unindexed)
        asAnonymous <- run(env, anonymous, Unindexed)
        approving   <- run(env, stranger, approve("com.google.guava", "guava"))
        asBearer    <- run(env, bearer("anything"), approve("com.google.guava", "guava"))
        listed      <- run(env, admin, Unindexed)
      } yield expect.all(
        asStranger.left.exists(_.contains("admin")),
        asAnonymous.isLeft,
        approving.left.exists(_.contains("admin")),
        asBearer.left.exists(_.contains("ingest control-plane")),
        // Every library a repository uses, the private one's included, and never the JDK.
        listed.map(names) == Right(List("com.google.guava:guava", "junit:junit"))
      )
    }
  }

  test("an approval shows on the list with the admin's login, and bad coordinates are refused") {
    val api = harness("artifact_api_approve")
    api.withEnv { env =>
      for {
        approved <- run(env, admin, approve("com.google.guava", "guava"))
        bad      <- run(env, admin, approve("../etc", "passwd"))
        listed   <- run(env, admin, Unindexed)
        standing <- run(env, admin, "{ approvedArtifacts { groupId artifactId approvedBy } }")
      } yield {
        val guava = listed.toOption.flatMap(
          at(_, "unindexedArtifacts").values.flatMap(_.find(nameOf(_) == "com.google.guava:guava"))
        )
        expect.all(
          approved == Right(Json.obj("approveArtifact" -> Json.True)),
          bad.left.exists(_.contains("not a Maven group id")),
          guava.flatMap(_.hcursor.get[Boolean]("approved").toOption) == Some(true),
          guava.flatMap(_.hcursor.get[String]("approvedBy").toOption) == Some("Octocat"),
          guava.map(states) == Some(List("QUEUED")),
          standing.map(_.noSpaces).exists(_.contains("\"artifactId\":\"guava\""))
        )
      }
    }
  }

  test("the admin panel's queries run by hash, as the panel sends them, and only for an admin") {
    import caliban.Value.StringValue
    import horizon.queries.AdminQueries
    val api   = harness("artifact_api_panel")
    val guava = Map(
      "groupId"    -> StringValue("com.google.guava"),
      "artifactId" -> StringValue("guava")
    )
    api.withEnv { env =>
      for {
        refused  <- persisted(env, stranger, AdminQueries.ApproveArtifact, guava)
        approved <- persisted(env, admin, AdminQueries.ApproveArtifact, guava)
        listed   <- persisted(
                    env,
                    admin,
                    AdminQueries.UnindexedLibraries,
                    Map("query" -> StringValue("guava"))
                  )
        standing <- persisted(env, admin, AdminQueries.ApprovedLibraries, Map.empty)
        revoked  <- persisted(env, admin, AdminQueries.RevokeArtifactApproval, guava)
      } yield expect.all(
        refused.left.exists(_.contains("admin")),
        approved == Right(Json.obj("approveArtifact" -> Json.True)),
        listed.map(names) == Right(List("com.google.guava:guava")),
        standing.map(at(_, "approvedArtifacts").values.toList.flatten.map(nameOf)) ==
          Right(List("com.google.guava:guava")),
        revoked == Right(Json.obj("revokeArtifactApproval" -> Json.True))
      )
    }
  }

  test(
    "an indexer claims an approved version, uploads it as a release of its artifact, and is done"
  ) {
    val api   = harness("artifact_api_indexer")
    val bytes = ByteVector.encodeUtf8("an index").getOrElse(ByteVector.empty)
    api.withEnv { env =>
      for {
        token    <- indexerToken(env)
        indexer   = bearer(token)
        nothing  <- one[Option[Claimed]](env, indexer, Claim, "claimArtifactIndex")
        _        <- run(env, admin, approve("com.google.guava", "guava"))
        claimed  <- one[Option[Claimed]](env, indexer, Claim, "claimArtifactIndex")
        claim     = claimed.getOrElse(Claimed("", "", "", "", 0))
        indexing <- run(env, admin, Unindexed)
        created  <- one[Created](
                     env,
                     indexer,
                     createUpload(claim.claimId, bytes.size.toInt),
                     "createArtifactIndexUpload"
                   )
        _ <- api.objects.put(URI(created.presignedPutUrl).getPath.stripPrefix("/"), bytes)
        // Whoever else holds the upload's id cannot finalize it: not a signed-in person, and
        // not this token through the door GHE's credentials use.
        byHuman  <- run(env, admin, genericFinalize(created.uploadId))
        byBearer <- run(env, indexer, genericFinalize(created.uploadId))
        done     <- one[String](
                  env,
                  indexer,
                  finalizeUpload(claim.claimId),
                  "finalizeArtifactIndexUpload",
                  "ingestJobId"
                )
        again <- run(env, indexer, finalizeUpload(claim.claimId))
        after <- run(env, admin, Unindexed)
        rest  <- one[Option[Claimed]](env, indexer, Claim, "claimArtifactIndex")
      } yield {
        val stored = api.database.withConnection(
          _.query(
            """SELECT r.ghe_org, r.ghe_name, r.visibility, r.ghe_repo_id IS NULL,
                      u.ref, u.kind, u.commit_sha, j.id::text
                 FROM index_upload u
                 JOIN repo r ON r.id = u.repo_id
                 JOIN ingest_job j ON j.upload_id = u.id"""
          )(row =>
            (
              row.getString(1),
              row.getString(2),
              row.getString(3),
              row.getBoolean(4),
              row.getString(5),
              row.getString(6),
              row.getString(7),
              row.getString(8)
            )
          )
        )
        expect.all(
          nothing.isEmpty,
          claim == Claimed(claim.claimId, "com.google.guava", "guava", "33.0.0-jre", 1),
          indexing.map(statesOf("guava")) == Right(List("INDEXING")),
          byHuman.left.exists(_.contains("not authorized")),
          byBearer.left.exists(_.contains("not authorized")),
          stored == Vector(
            (
              "maven:com.google.guava",
              "guava",
              "internal",
              true,
              "refs/tags/33.0.0-jre",
              "release",
              Sha,
              done
            )
          ),
          // The claim ended with the upload, so there is nothing left to finalize under it.
          again.left.exists(_.contains("lease has run out")),
          after.map(statesOf("guava")) == Right(List("INGESTING")),
          // junit was never approved.
          rest.isEmpty
        )
      }
    }
  }

  // ADR 0052: approving an artifact approves its other builds.

  private val Unexpanded: String = "{ unexpandedArtifactApprovals { groupId artifactId } }"

  private def expand(artifact: String, base: String, builds: String*): String =
    s"""mutation { expandArtifactApproval(input: {
       |  groupId: "org.typelevel", artifactId: "$artifact", baseArtifactId: "$base",
       |  builds: [${builds.map(b => s"\"$b\"").mkString(", ")}]
       |}) }""".stripMargin

  test(
    "an indexer finds an approved artifact's other builds: they are approved with it, and its upload says they are one package"
  ) {
    val api = harness("artifact_api_builds")
    api.database.withConnection { connection =>
      val rows     = Rows(connection)
      val snapshot = rows.snapshot(rows.repo("acme", "front-and-back"), commitSha = Rows.sha(2))
      rows.consumes(rows.pkg("maven/org.typelevel/cats-core_3", "2.13.0"), snapshot)
      rows.consumes(rows.pkg("maven/org.typelevel/cats-core_sjs1_3", "2.13.0"), snapshot)
    }
    val bytes = ByteVector.encodeUtf8("an index").getOrElse(ByteVector.empty)
    api.withEnv { env =>
      for {
        token   <- indexerToken(env)
        indexer  = bearer(token)
        _       <- run(env, admin, approve("org.typelevel", "cats-core_3"))
        pending <- run(env, indexer, Unexpanded)
        // What an admin approved is the indexer's to look up, and nobody else's.
        byAdmin  <- run(env, admin, Unexpanded)
        asAdmin  <- run(env, admin, expand("cats-core_3", "cats-core", "cats-core_2.13"))
        expanded <- one[Int](
                      env,
                      indexer,
                      // The repository lists the artifact itself, two other builds, and a
                      // library whose name only starts the same way.
                      expand(
                        "cats-core_3",
                        "cats-core",
                        "cats-core_3",
                        "cats-core_sjs1_3",
                        "cats-core_2.13",
                        "cats-effect_3"
                      ),
                      "expandArtifactApproval"
                    )
        after   <- run(env, indexer, Unexpanded)
        listed  <- run(env, admin, Unindexed)
        claimed <- List
                     .fill(2)(one[Option[Claimed]](env, indexer, Claim, "claimArtifactIndex"))
                     .sequence
        jvm      = claimed.flatten.find(_.artifactId == "cats-core_3")
        created <- jvm.traverse(claim =>
                     one[Created](
                       env,
                       indexer,
                       createUpload(claim.claimId, bytes.size.toInt),
                       "createArtifactIndexUpload"
                     )
                   )
      } yield {
        val staged = api.database.withConnection(
          _.query("SELECT name_a, name_b FROM index_upload_alias ORDER BY name_b")(row =>
            (row.getString(1), row.getString(2))
          )
        )
        expect.all(
          pending.map(_.noSpaces).exists(_.contains("cats-core_3")),
          byAdmin.isLeft,
          asAdmin.isLeft,
          expanded == 2,
          after.map(at(_, "unexpandedArtifactApprovals").values.toList.flatten) == Right(Nil),
          // The Scala.js build shows as approved, by the admin who approved the JVM one.
          listed.exists(data =>
            at(data, "unindexedArtifacts").values.toList.flatten.exists(artifact =>
              artifact.hcursor.get[String]("artifactId").contains("cats-core_sjs1_3") &&
                artifact.hcursor.get[Option[String]]("approvedBy").contains(Some("Octocat")) &&
                // And as a build of the library the JVM one is a build of, for the panel.
                artifact.hcursor.get[Option[String]]("baseArtifactId").contains(Some("cats-core"))
            )
          ),
          claimed.flatten.map(_.artifactId).toSet == Set("cats-core_3", "cats-core_sjs1_3"),
          created.isDefined,
          staged == Vector(
            ("maven/org.typelevel/cats-core_3", "maven/org.typelevel/cats-core_2.13"),
            ("maven/org.typelevel/cats-core_3", "maven/org.typelevel/cats-core_sjs1_3")
          )
        )
      }
    }
  }

  test("an indexer says why it could not index a version, and the admin sees it") {
    val api = harness("artifact_api_fail")
    api.withEnv { env =>
      for {
        token   <- indexerToken(env)
        indexer  = bearer(token)
        _       <- run(env, admin, approve("junit", "junit"))
        claimed <- one[Option[Claimed]](env, indexer, Claim, "claimArtifactIndex")
        claimId  = claimed.map(_.claimId).getOrElse("")
        failed  <- run(
                    env,
                    indexer,
                    s"""mutation { failArtifactIndex(input: {
                       |  claimId: "$claimId", outcome: UNSUPPORTED, detail: "no sources jar"
                       |}) }""".stripMargin
                  )
        listed  <- run(env, admin, Unindexed)
        retried <- run(
                     env,
                     admin,
                     """mutation { retryArtifactIndex(
                       |  groupId: "junit", artifactId: "junit", version: "4.13.2") }""".stripMargin
                   )
        requeue <- run(env, admin, Unindexed)
      } yield {
        val junit = listed.toOption.flatMap(
          at(_, "unindexedArtifacts").values.flatMap(_.find(nameOf(_) == "junit:junit"))
        )
        expect.all(
          failed == Right(Json.obj("failArtifactIndex" -> Json.True)),
          junit.map(states) == Some(List("UNSUPPORTED")),
          junit.map(_.noSpaces).exists(_.contains("no sources jar")),
          retried == Right(Json.obj("retryArtifactIndex" -> Json.True)),
          requeue.map(statesOf("junit")) == Right(List("QUEUED"))
        )
      }
    }
  }

  test("neither kind of token passes for the other, and no upload names a Maven repository") {
    val api = harness("artifact_api_tokens")
    api.withEnv { env =>
      for {
        indexerRaw <- indexerToken(env)
        repo        = RepoId(api.database.withConnection(Rows(_).repo("acme", "library")))
        uploadRaw  <- env.resources.pool
                       .use(UploadTokens.sql(_).issue("ci", List(repo), None))
                       .map(_._2)
        _ <- run(env, admin, approve("com.google.guava", "guava"))
        // A repository's upload token is not an indexer's.
        claiming <- run(env, bearer(uploadRaw), Claim)
        // An indexer's token uploads for no repository, GHE's or otherwise.
        uploading <- run(env, bearer(indexerRaw), ordinaryUpload("acme", "library"))
        // And nobody uploads to an artifact's row through the ordinary door.
        asMaven <- run(env, admin, ordinaryUpload("maven:com.google.guava", "guava"))
        listed  <- env.resources.pool.use(UploadTokens.sql(_).list())
      } yield expect.all(
        claiming.left.exists(_.contains("artifact indexer")),
        uploading.left.exists(_.contains("not authorized")),
        asMaven.left.exists(_.contains("invalid repository org or name")),
        listed.map(token => (token.name, token.scope.wireName)).toSet ==
          Set(("ci", "repositories"), ("indexer", "artifacts"))
      )
    }
  }

  test("an upload needs the claim that is still held, and a commit that is one") {
    val api = harness("artifact_api_claim")
    api.withEnv { env =>
      for {
        token <- indexerToken(env)
        other <- env.resources.pool
                   .use(UploadTokens.sql(_).issueForArtifacts("another", None))
                   .map(_._2)
        _        <- run(env, admin, approve("com.google.guava", "guava"))
        claimed  <- one[Option[Claimed]](env, bearer(token), Claim, "claimArtifactIndex")
        claimId   = claimed.map(_.claimId).getOrElse("")
        theirs   <- run(env, bearer(other), createUpload(claimId, 8))
        unknown  <- run(env, bearer(token), createUpload(java.util.UUID.randomUUID().toString, 8))
        garbled  <- run(env, bearer(token), createUpload("not-a-claim", 8))
        badSha   <- run(env, bearer(token), createUpload(claimId, 8).replace(Sha, "v33.0.0"))
        tooEarly <- run(env, bearer(token), finalizeUpload(claimId))
      } yield expect.all(
        theirs.left.exists(_.contains("no such claim")),
        unknown.left.exists(_.contains("no such claim")),
        garbled.left.exists(_.contains("not a valid claim id")),
        badSha.left.exists(_.contains("commitSha")),
        tooEarly.left.exists(_.contains("no upload was created"))
      )
    }
  }

  test(
    "across repositories an artifact is counted by the release indexed last, a repository by its branch"
  ) {
    def lib(version: String): String =
      s"scip-java maven maven/com.thirdparty/lib $version com/thirdparty/Widget#"
    val api = harness("artifact_api_counting")
    api.database.withConnection { connection =>
      val rows                                                                = Rows(connection)
      val artifact                                                            = rows.repo("maven:com.thirdparty", "lib")
      val own                                                                 = rows.repo("acme", "own")
      def calls(repo: Long, snapshot: Long, symbol: String, count: Int): Unit =
        rows.posting(
          rows.symbol(symbol, repo),
          rows.document(snapshot, s"Caller$snapshot.java"),
          snapshot,
          repo,
          refCount = count
        )
      val older = rows.snapshot(artifact, Rows.sha(21), kind = "release", ref = "refs/tags/1.0.0")
      val newer = rows.snapshot(artifact, Rows.sha(22), kind = "release", ref = "refs/tags/2.0.0")
      val _     = connection.exec(
        "UPDATE snapshot SET indexed_at = now() - interval '1 day' WHERE id = ?",
        older
      )
      calls(artifact, older, lib("1.0.0"), 5)
      calls(artifact, newer, lib("2.0.0"), 2)
      // A GHE repository's own release is never what it is counted by (ADR 0027).
      val tagged = rows.snapshot(own, Rows.sha(23), kind = "release", ref = "refs/tags/v1")
      val head   = rows.snapshot(own, Rows.sha(24))
      calls(own, tagged, lib("3.0.0"), 7)
      calls(own, head, lib("4.0.0"), 1)
    }
    api.withEnv { env =>
      one[Int](
        env,
        admin,
        s"""{ symbol(text: "${lib("2.0.0")}") { references(scope: GLOBAL) { totalCount } } }""",
        "symbol",
        "references",
        "totalCount"
      ).map(expect.same(3, _))
    }
  }

  // ---- helpers ----

  private final case class Claimed(
      claimId: String,
      groupId: String,
      artifactId: String,
      version: String,
      attempt: Int
  ) derives Decoder

  private final case class Created(uploadId: String, presignedPutUrl: String) derives Decoder

  private def indexerToken(env: Env): IO[String] =
    env.resources.pool.use(UploadTokens.sql(_).issueForArtifacts("indexer", None)).map(_._2)

  private def genericFinalize(uploadId: String): String =
    s"""mutation { finalizeIndexUpload(uploadId: "$uploadId") { id } }"""

  private def ordinaryUpload(org: String, name: String): String =
    s"""mutation { createIndexUpload(input: {
       |  repo: { org: "$org", name: "$name", defaultBranch: "main" },
       |  commitSha: "$Sha", ref: "refs/heads/main", kind: BRANCH_HEAD,
       |  sizeBytes: 8, gheToken: "ghe-token"
       |}) { uploadId } }""".stripMargin

  private def at(json: Json, field: String): ACursor = json.hcursor.downField(field)

  private def nameOf(artifact: Json): String =
    (artifact.hcursor.get[String]("groupId"), artifact.hcursor.get[String]("artifactId")) match {
      case (Right(group), Right(name)) => s"$group:$name"
      case _                           => artifact.noSpaces
    }

  private def names(data: Json): List[String] =
    at(data, "unindexedArtifacts").values.toList.flatten.map(nameOf)

  private def states(artifact: Json): List[String] =
    artifact.hcursor
      .downField("versions")
      .values
      .toList
      .flatten
      .flatMap(_.hcursor.get[String]("state").toOption)

  private def statesOf(artifactId: String)(data: Json): List[String] =
    at(data, "unindexedArtifacts").values.toList.flatten
      .filter(_.hcursor.get[String]("artifactId").contains(artifactId))
      .flatMap(states)

  /** The response's data, or its errors as one string. */
  private def run(env: Env, viewer: ViewerContext, query: String): IO[Either[String, Json]] =
    runZio(
      GraphQLApi.build(env).flatMap { api =>
        ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
          interpreter
            .provideEnvironment(ZEnvironment(viewer))
            .executeRequest(GraphQLRequest(query = Some(query)))
        }
      }
    ).flatMap { response =>
      if response.errors.nonEmpty then IO.pure(Left(response.errors.mkString("; ")))
      else IO.fromEither(io.circe.parser.parse(response.data.toString)).map(Right(_))
    }

  /** As [[run]], sent the way a client sends a persisted query: its hash, no text. */
  private def persisted(
      env: Env,
      viewer: ViewerContext,
      query: horizon.queries.PersistedQuery,
      variables: Map[String, caliban.InputValue]
  ): IO[Either[String, Json]] = {
    import caliban.{InputValue, Value}
    val request = GraphQLRequest(
      operationName = Some(query.operationName),
      variables = Some(variables),
      extensions = Some(
        Map(
          "persistedQuery" -> InputValue.ObjectValue(
            Map("version" -> Value.IntValue(1), "sha256Hash" -> Value.StringValue(query.hash))
          )
        )
      )
    )
    runZio(
      GraphQLApi.build(env, Main.PersistedQueries).flatMap { api =>
        ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
          interpreter.provideEnvironment(ZEnvironment(viewer)).executeRequest(request)
        }
      }
    ).flatMap { response =>
      if response.errors.nonEmpty then IO.pure(Left(response.errors.mkString("; ")))
      else IO.fromEither(io.circe.parser.parse(response.data.toString)).map(Right(_))
    }
  }

  private def one[A: Decoder](
      env: Env,
      viewer: ViewerContext,
      query: String,
      path: String*
  ): IO[A] =
    CrossRepoIngest.graphql[A](env, viewer, query, path*)
}
