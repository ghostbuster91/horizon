package horizon.api

import java.time.Instant
import java.util.Date

import caliban.{CalibanError, GraphQLRequest, GraphQLResponse}
import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Ref}
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.{JWKSet, RSAKey}
import com.nimbusds.jose.{JWSAlgorithm, JWSHeader}
import com.nimbusds.jwt.{JWTClaimsSet, SignedJWT}
import org.http4s.Uri
import weaver.SimpleIOSuite
import zio.{Runtime, Unsafe, ZEnvironment, ZIO}

import horizon.auth.{
  AuthenticatedSession,
  GheActionsOidc,
  GheActionsOidcConfig,
  GheRepository,
  GheRepositoryLookup,
  JwksSource,
  UploadTokens,
  UserId
}
import horizon.db.{GheRepoId, Jdbc, Rows, TestPostgres, Visibility}
import horizon.objects.InMemoryObjectStore

import Jdbc.*

/** ADR 0018: a repository's visibility comes from GHE through each kind of uploader, never
  * from the mutation — the signed OIDC claim, GHE asked with the token an upload-token
  * upload brings, GHE asked as the human uploading — and every way GHE cannot answer
  * refuses the upload rather than guessing.
  */
object UploadVisibilitySuite extends SimpleIOSuite {

  private given IORuntime = IORuntime.global

  private val database = TestPostgres.migrated("api_upload_visibility")
  private val objects  = InMemoryObjectStore.create.unsafeRunSync()

  /** What GHE answers, by `(token, owner/name)`; every question asked is recorded. */
  private final class Ghe(
      answers: Map[(String, String), GheRepository],
      asked: Ref[IO, List[(String, String)]]
  ) extends GheRepositoryLookup[IO] {
    override def describe(
        accessToken: String,
        owner: String,
        name: String
    ): IO[Option[GheRepository]] =
      asked
        .update(_ :+ (accessToken, s"$owner/$name"))
        .as(answers.get((accessToken, s"$owner/$name")))
  }

  private val issuer      = "https://ghe.example.com/_services/token"
  private val audience    = "horizon"
  private val key: RSAKey =
    RSAKeyGenerator(2048).keyID("upload-visibility").generate()

  private val oidc = GheActionsOidc.instance(
    new JwksSource[IO] {
      private val set                       = JWKSet(java.util.List.of(key.toPublicJWK()))
      override def current: IO[JWKSet]      = IO.pure(set)
      override def forceRefresh: IO[JWKSet] = current
    },
    GheActionsOidcConfig(issuer, audience, Uri.unsafeFromString("https://ghe.example.com/jwks"))
  )

  /** A token as GHE mints one for a job it started for `Rows.sha(commit)` on `ref`. */
  private def actionsToken(
      repository: String,
      visibility: String,
      id: Long,
      commit: Int,
      ref: String = "refs/heads/main",
      refProtected: Boolean = false,
      event: String = "push"
  ): String = {
    val claims = JWTClaimsSet
      .Builder()
      .issuer(issuer)
      .audience(audience)
      .subject(s"repo:$repository:ref:$ref")
      .claim("repository", repository)
      .claim("repository_visibility", visibility)
      .claim("repository_id", id.toString)
      .claim("sha", Rows.sha(commit))
      .claim("ref", ref)
      .claim("ref_protected", refProtected.toString)
      .claim("event_name", event)
      .expirationTime(Date.from(Instant.now().plusSeconds(300)))
      .build()
    val signed =
      SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID).build(), claims)
    signed.sign(RSASSASigner(key))
    signed.serialize()
  }

  private def human(token: String): ViewerContext =
    ViewerContext(
      RequestIdentity.Human(AuthenticatedSession(UserId(1L), "octocat", token, Nil, Instant.MAX)),
      RepoAccess.signedIn(Set.empty)
    )

  private def bearer(token: String): ViewerContext =
    ViewerContext(RequestIdentity.Bearer(token), RepoAccess.publicOnly)

  private def runZio[A](task: zio.Task[A]): IO[A] =
    IO.fromFuture(IO(Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))))

  /** Runs `createIndexUpload` for `org/name` as `viewer`, with GHE answering `answers`;
    * returns the response and what GHE was asked.
    */
  private def create(
      viewer: ViewerContext,
      org: String,
      name: String,
      answers: Map[(String, String), GheRepository] = Map.empty,
      gheToken: Option[String] = None,
      commit: Int,
      ref: String = "refs/heads/main",
      kind: String = "BRANCH_HEAD",
      declaredDefaultBranch: String = "main"
  ): IO[(GraphQLResponse[CalibanError], List[(String, String)])] =
    Ref.of[IO, List[(String, String)]](Nil).flatMap { asked =>
      val harness  = new ApiHarness(database, objects, gheRepositories = Ghe(answers, asked))
      val ghe      = gheToken.fold("")(token => s""", gheToken: "$token"""")
      val mutation =
        s"""mutation {
           |  createIndexUpload(input: {
           |    repo: { org: "$org", name: "$name", defaultBranch: "$declaredDefaultBranch" },
           |    commitSha: "${Rows.sha(commit)}", ref: "$ref", kind: $kind,
           |    sizeBytes: 100, toolName: "scip-java"$ghe
           |  }) { uploadId }
           |}""".stripMargin
      harness.resources
        .map(_.copy(gheActionsOidc = oidc)(using IORuntime.global))
        .use { resources =>
          runZio(
            GraphQLApi.build(Env.live(resources)).flatMap { api =>
              ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
                interpreter
                  .provideEnvironment(ZEnvironment(viewer))
                  .executeRequest(GraphQLRequest(query = Some(mutation)))
              }
            }
          )
        }
        .flatMap(response => asked.get.map(response -> _))
    }

  private def visibilityOf(org: String, name: String): IO[Option[String]] =
    IO(
      database
        .withConnection(
          _.query("SELECT visibility FROM repo WHERE ghe_org = ? AND ghe_name = ?", org, name)(
            _.getString(1)
          )
        )
        .headOption
    )

  private def defaultBranchOf(org: String, name: String): IO[Option[String]] =
    IO(
      database
        .withConnection(
          _.query("SELECT default_branch FROM repo WHERE ghe_org = ? AND ghe_name = ?", org, name)(
            _.getString(1)
          )
        )
        .headOption
    )

  private def uploadToken(repoId: Long): IO[String] =
    horizon.db.Sessions
      .single(database.config)
      .use(UploadTokens.sql(_).issue("jenkins", List(horizon.scip.RepoId(repoId)), None))
      .map(_._2)

  test("an Actions upload records the token's signed repository_visibility, and GHE is not asked") {
    for {
      first <-
        create(bearer(actionsToken("acme/oidc", "public", 501L, 1)), "acme", "oidc", commit = 1)
      afterFirst <- visibilityOf("acme", "oidc")
      second     <-
        create(bearer(actionsToken("acme/oidc", "private", 501L, 2)), "acme", "oidc", commit = 2)
      afterSecond <- visibilityOf("acme", "oidc")
    } yield expect.all(
      first._1.errors.isEmpty,
      afterFirst == Some("public"),
      second._1.errors.isEmpty,
      afterSecond == Some("private"),
      first._2.isEmpty && second._2.isEmpty
    )
  }

  /** Every row GHE's ids `ids` are filed under: `(name, visibility, GHE id)`, oldest first. */
  private def rowsOf(ids: Long*): IO[List[(String, String, Long)]] =
    IO(
      database
        .withConnection(
          _.query(
            s"""SELECT ghe_name, visibility, ghe_repo_id FROM repo
                WHERE ghe_repo_id IN (${ids.mkString(", ")}) ORDER BY id"""
          )(r => (r.getString(1), r.getString(2), r.getLong(3)))
        )
        .toList
    )

  test("a renamed repository uploads into the row it already has, under its new name") {
    for {
      before <-
        create(
          bearer(actionsToken("acme/before", "internal", 601L, 20)),
          "acme",
          "before",
          commit = 20
        )
      after <-
        create(
          bearer(actionsToken("acme/after", "internal", 601L, 21)),
          "acme",
          "after",
          commit = 21
        )
      rows <- rowsOf(601L)
      old  <- visibilityOf("acme", "before")
    } yield expect.all(
      before._1.errors.isEmpty,
      after._1.errors.isEmpty,
      rows == List(("after", "internal", 601L)),
      old.isEmpty
    )
  }

  test("a new repository under an old name gets its own row and inherits nothing") {
    for {
      // A private `payments`, then a different, internal repository under the same name.
      first <- create(
                 bearer(actionsToken("acme/payments", "private", 701L, 22)),
                 "acme",
                 "payments",
                 commit = 22
               )
      second <- create(
                  bearer(actionsToken("acme/payments", "internal", 702L, 23)),
                  "acme",
                  "payments",
                  commit = 23
                )
      rows    <- rowsOf(701L, 702L)
      uploads <- IO(
                   database.withConnection(
                     _.query(
                       """SELECT r.ghe_repo_id FROM index_upload iu JOIN repo r ON r.id = iu.repo_id
                           WHERE r.ghe_repo_id IN (701, 702) ORDER BY iu.commit_sha"""
                     )(_.getLong(1)).toList
                   )
                 )
    } yield expect.all(
      first._1.errors.isEmpty,
      second._1.errors.isEmpty,
      rows.map(_._3) == List(701L, 702L),
      // The old row is off the name and hidden, whatever the new repository's visibility.
      rows.headOption.exists((name, visibility, _) =>
        name != "payments" && visibility == "private"
      ),
      rows.lastOption.map(row => (row._1, row._2)) == Some(("payments", "internal")),
      // Each upload stayed with its own repository.
      uploads == List(701L, 702L)
    )
  }

  test("an upload token does not cover a different repository that took its repository's name") {
    for {
      id     <- IO(database.withConnection(Rows(_).repo("acme", "handed-over", "private")))
      secret <- uploadToken(id)
      mine    =
        GheRepository(
          GheRepoId(801L),
          "acme/handed-over",
          Visibility.Internal,
          canPush = false,
          defaultBranch = "main"
        )
      theirs =
        GheRepository(
          GheRepoId(802L),
          "acme/handed-over",
          Visibility.Public,
          canPush = false,
          defaultBranch = "main"
        )
      first <- create(
                 bearer(secret),
                 "acme",
                 "handed-over",
                 Map(("ghp_ci", "acme/handed-over") -> mine),
                 gheToken = Some("ghp_ci"),
                 commit = 24
               )
      second <- create(
                  bearer(secret),
                  "acme",
                  "handed-over",
                  Map(("ghp_ci", "acme/handed-over") -> theirs),
                  gheToken = Some("ghp_ci"),
                  commit = 25
                )
      rows <- rowsOf(801L, 802L)
    } yield expect.all(
      first._1.errors.isEmpty,
      second._1.errors.exists(_.toString.contains("used to have that name")),
      rows == List(("handed-over", "internal", 801L))
    )
  }

  test("an Actions upload records the default branch it declares: its token has no claim for one") {
    for {
      result <- create(
                  bearer(actionsToken("acme/declares", "internal", 310L, 71)),
                  "acme",
                  "declares",
                  commit = 71,
                  declaredDefaultBranch = "develop"
                )
      branch <- defaultBranchOf("acme", "declares")
    } yield expect.all(
      result._1.errors.isEmpty,
      result._2.isEmpty,
      branch == Some("develop")
    )
  }

  test("an upload-token upload records what GHE answers for the GHE token it brings") {
    for {
      id     <- IO(database.withConnection(Rows(_).repo("acme", "jenkins", "private")))
      secret <- uploadToken(id)
      answer  = GheRepository(
                 GheRepoId(301L),
                 "acme/jenkins",
                 Visibility.Internal,
                 canPush = false,
                 defaultBranch = "trunk"
               )
      result <- create(
                  bearer(secret),
                  "acme",
                  "jenkins",
                  Map(("ghp_jenkins", "acme/jenkins") -> answer),
                  gheToken = Some("ghp_jenkins"),
                  commit = 3
                )
      recorded <- visibilityOf("acme", "jenkins")
      branch   <- defaultBranchOf("acme", "jenkins")
    } yield expect.all(
      result._1.errors.isEmpty,
      result._2 == List("ghp_jenkins" -> "acme/jenkins"),
      recorded == Some("internal"),
      // GHE's, not the `main` the upload declared.
      branch == Some("trunk")
    )
  }

  test("an upload-token upload without a GHE token is refused, and the repo keeps its visibility") {
    for {
      id       <- IO(database.withConnection(Rows(_).repo("acme", "no-ghe", "private")))
      secret   <- uploadToken(id)
      result   <- create(bearer(secret), "acme", "no-ghe", commit = 4)
      recorded <- visibilityOf("acme", "no-ghe")
    } yield expect.all(
      result._1.errors.exists(_.toString.contains("--ghe-token")),
      recorded == Some("private")
    )
  }

  test("an upload-token upload whose GHE token cannot see the repository is refused") {
    for {
      id       <- IO(database.withConnection(Rows(_).repo("acme", "hidden", "private")))
      secret   <- uploadToken(id)
      result   <- create(bearer(secret), "acme", "hidden", gheToken = Some("ghp_other"), commit = 5)
      recorded <- visibilityOf("acme", "hidden")
    } yield expect.all(result._1.errors.nonEmpty, recorded == Some("private"))
  }

  test("a GHE token alone, without an upload token, authorizes nothing") {
    val answer = GheRepository(
      GheRepoId(302L),
      "acme/forged",
      Visibility.Public,
      canPush = true,
      defaultBranch = "main"
    )
    for {
      _      <- IO(database.withConnection(Rows(_).repo("acme", "forged", "private")))
      result <- create(
                  bearer("not-an-upload-token"),
                  "acme",
                  "forged",
                  Map(("ghp_x", "acme/forged") -> answer),
                  gheToken = Some("ghp_x"),
                  commit = 6
                )
      recorded <- visibilityOf("acme", "forged")
    } yield expect.all(result._1.errors.nonEmpty, result._2.isEmpty, recorded == Some("private"))
  }

  test("a signed-in human GHE lets push uploads, and the repo gets GHE's visibility") {
    val answer = GheRepository(
      GheRepoId(303L),
      "acme/manual",
      Visibility.Private,
      canPush = true,
      defaultBranch = "trunk"
    )
    for {
      result <- create(
                  human("ghu_alice"),
                  "acme",
                  "manual",
                  Map(("ghu_alice", "acme/manual") -> answer),
                  commit = 7
                )
      recorded <- visibilityOf("acme", "manual")
      branch   <- defaultBranchOf("acme", "manual")
    } yield expect.all(
      result._1.errors.isEmpty,
      result._2 == List("ghu_alice" -> "acme/manual"),
      recorded == Some("private"),
      // GHE's, not the `main` the upload declared.
      branch == Some("trunk")
    )
  }

  test("a signed-in human who can only read the repository may not upload for it") {
    val answer = GheRepository(
      GheRepoId(304L),
      "acme/readonly",
      Visibility.Public,
      canPush = false,
      defaultBranch = "main"
    )
    for {
      result <- create(
                  human("ghu_bob"),
                  "acme",
                  "readonly",
                  Map(("ghu_bob", "acme/readonly") -> answer),
                  commit = 8
                )
      recorded <- visibilityOf("acme", "readonly")
    } yield expect.all(result._1.errors.nonEmpty, recorded.isEmpty)
  }

  test("GHE describing a different repository (a rename) refuses the upload") {
    val answer = GheRepository(
      GheRepoId(305L),
      "acme/renamed",
      Visibility.Public,
      canPush = true,
      defaultBranch = "main"
    )
    for {
      result <- create(
                  human("ghu_carol"),
                  "acme",
                  "old-name",
                  Map(("ghu_carol", "acme/old-name") -> answer),
                  commit = 9
                )
      recorded <- visibilityOf("acme", "old-name")
    } yield expect.all(result._1.errors.nonEmpty, recorded.isEmpty)
  }

  test("an anonymous caller may not upload") {
    create(
      ViewerContext(RequestIdentity.Anonymous, RepoAccess.publicOnly),
      "acme",
      "anon",
      commit = 10
    )
      .map(result => expect(result._1.errors.nonEmpty))
  }

  test("createIndexUpload rejects path-traversal org or name before calling GHE") {
    for {
      parent <- create(human("ghu_alice"), "..", "meta", commit = 11)
      slash  <- create(human("ghu_alice"), "acme", "a/b", commit = 12)
    } yield expect.all(
      parent._1.errors.exists(_.toString.contains("invalid repository")),
      parent._2.isEmpty,
      slash._1.errors.exists(_.toString.contains("invalid repository")),
      slash._2.isEmpty
    )
  }

  /** Runs `finalizeIndexUpload` as `viewer`, with a GHE that knows no repository. */
  private def runFinalize(
      viewer: ViewerContext,
      uploadId: String
  ): IO[GraphQLResponse[CalibanError]] = {
    val asked   = Ref.unsafe[IO, List[(String, String)]](Nil)
    val harness = new ApiHarness(database, objects, gheRepositories = Ghe(Map.empty, asked))
    val query   = s"""mutation { finalizeIndexUpload(uploadId: "$uploadId") { id } }"""
    harness.resources
      .map(_.copy(gheActionsOidc = oidc)(using IORuntime.global))
      .use { resources =>
        runZio(
          GraphQLApi.build(Env.live(resources)).flatMap { api =>
            ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
              interpreter
                .provideEnvironment(ZEnvironment(viewer))
                .executeRequest(GraphQLRequest(query = Some(query)))
            }
          }
        )
      }
  }

  private def uploadIdOf(created: GraphQLResponse[CalibanError]): String =
    created.data.toString.split("uploadId\":\"").drop(1).head.takeWhile(_ != '"')

  private def errorsOf(response: GraphQLResponse[CalibanError]): String =
    response.errors.map(_.toString).mkString

  test("an Actions upload naming a commit other than the token's is refused, and records nothing") {
    for {
      result <- create(
                  bearer(actionsToken("acme/other-commit", "public", 901L, commit = 40)),
                  "acme",
                  "other-commit",
                  commit = 41
                )
      recorded <- visibilityOf("acme", "other-commit")
    } yield expect.all(
      errorsOf(result._1).contains(s"is for commit ${Rows.sha(40)}"),
      recorded.isEmpty
    )
  }

  test("an Actions upload naming a ref other than the token's is refused, and records nothing") {
    for {
      // A job on a feature branch, uploading as if it had run on `main`.
      result <- create(
                  bearer(
                    actionsToken("acme/other-ref", "public", 902L, 42, ref = "refs/heads/feature")
                  ),
                  "acme",
                  "other-ref",
                  commit = 42
                )
      recorded <- visibilityOf("acme", "other-ref")
    } yield expect.all(
      errorsOf(result._1).contains("is for refs/heads/feature"),
      recorded.isEmpty
    )
  }

  test("an Actions release needs no protected ref") {
    val tag = "refs/tags/v1.0.0"
    create(
      bearer(actionsToken("acme/released", "internal", 903L, 43, tag)),
      "acme",
      "released",
      commit = 43,
      ref = tag,
      kind = "RELEASE"
    ).map(result => expect(result._1.errors.isEmpty))
  }

  /** Whether each upload of `commits` was recorded as from a protected ref, by commit. */
  private def protectedUploads(commits: Int*): IO[List[Boolean]] =
    IO(
      database.withConnection(
        _.query(
          s"""SELECT from_protected_ref FROM index_upload
               WHERE commit_sha IN (${commits.map(c => s"'${Rows.sha(c)}'").mkString(", ")})
               ORDER BY commit_sha"""
        )(_.getBoolean(1)).toList
      )
    )

  test("a pull request's job uploads its head commit, under the pull request's own ref") {
    val pull = "refs/pull/7/merge"
    // GHE started the job for the merge commit, 60. The checkout it indexed is the head, 61.
    def token(refProtected: Boolean = false) =
      bearer(
        actionsToken("acme/pulls", "internal", 907L, 60, pull, refProtected, "pull_request")
      )
    for {
      head     <- create(token(), "acme", "pulls", commit = 61, ref = pull)
      merge    <- create(token(), "acme", "pulls", commit = 60, ref = pull)
      asBranch <- create(token(), "acme", "pulls", commit = 62, ref = "refs/heads/main")
      release  <- create(token(), "acme", "pulls", commit = 63, ref = pull, kind = "RELEASE")
      // Whatever GHE says of the ref, a pull request's upload is never a protected one.
      claimed  <- create(token(refProtected = true), "acme", "pulls", commit = 64, ref = pull)
      recorded <- protectedUploads(61, 60, 64)
    } yield expect.all(
      head._1.errors.isEmpty,
      merge._1.errors.isEmpty,
      errorsOf(asBranch._1).contains(s"is for $pull"),
      errorsOf(release._1).contains("not a release"),
      claimed._1.errors.isEmpty,
      recorded == List(false, false, false)
    )
  }

  test("a job that is not a pull request's is held to its commit, whatever its ref looks like") {
    val pull = "refs/pull/7/merge"
    create(
      bearer(actionsToken("acme/pulls-push", "internal", 908L, 65, pull)),
      "acme",
      "pulls-push",
      commit = 66,
      ref = pull
    ).map(result => expect(errorsOf(result._1).contains(s"is for commit ${Rows.sha(65)}")))
  }

  test("an Actions token for another commit or ref cannot finalize an upload") {
    def token(commit: Int, ref: String = "refs/heads/main") =
      bearer(actionsToken("acme/finalized", "internal", 904L, commit, ref))
    for {
      created     <- create(token(45), "acme", "finalized", commit = 45)
      uploadId     = uploadIdOf(created._1)
      otherCommit <- runFinalize(token(46), uploadId)
      otherRef    <- runFinalize(token(45, "refs/heads/feature"), uploadId)
      same        <- runFinalize(token(45), uploadId)
    } yield expect.all(
      created._1.errors.isEmpty,
      errorsOf(otherCommit).contains("upload not found or not authorized"),
      errorsOf(otherRef).contains("upload not found or not authorized"),
      // Authorized, and so told what is actually wrong: nothing was PUT.
      errorsOf(same).contains("no object was ever uploaded")
    )
  }

  test("an upload is recorded as from a protected ref on GHE's word alone") {
    val answer =
      GheRepository(
        GheRepoId(906L),
        "acme/provenance",
        Visibility.Internal,
        canPush = true,
        defaultBranch = "main"
      )
    def token(commit: Int, refProtected: Boolean) =
      bearer(actionsToken("acme/provenance", "internal", 906L, commit, refProtected = refProtected))
    for {
      guarded <- create(token(48, true), "acme", "provenance", commit = 48)
      open    <- create(token(49, false), "acme", "provenance", commit = 49)
      // A human names `main` too, and may push to the repository; GHE said nothing of the ref.
      byHand <- create(
                  human("ghu_alice"),
                  "acme",
                  "provenance",
                  Map(("ghu_alice", "acme/provenance") -> answer),
                  commit = 50
                )
      recorded <- protectedUploads(48, 49, 50)
    } yield expect.all(
      guarded._1.errors.isEmpty && open._1.errors.isEmpty && byHand._1.errors.isEmpty,
      recorded == List(true, false, false)
    )
  }

  test("an upload token is not held to a commit or ref: it has no job GHE vouches for") {
    for {
      id     <- IO(database.withConnection(Rows(_).repo("acme", "jenkins-release", "private")))
      secret <- uploadToken(id)
      answer  =
        GheRepository(
          GheRepoId(905L),
          "acme/jenkins-release",
          Visibility.Internal,
          canPush = false,
          defaultBranch = "main"
        )
      result <- create(
                  bearer(secret),
                  "acme",
                  "jenkins-release",
                  Map(("ghp_jenkins", "acme/jenkins-release") -> answer),
                  gheToken = Some("ghp_jenkins"),
                  commit = 47,
                  ref = "refs/tags/v2.0.0",
                  kind = "RELEASE"
                )
    } yield expect(result._1.errors.isEmpty)
  }

  test(
    "finalizeIndexUpload rejects anonymous callers before lookup and never leaks private repo names"
  ) {
    val secretRepo =
      GheRepository(
        GheRepoId(306L),
        "secret-org/secret-repo",
        Visibility.Private,
        canPush = true,
        defaultBranch = "main"
      )
    for {
      created <- create(
                   human("ghu_owner"),
                   "secret-org",
                   "secret-repo",
                   Map(("ghu_owner", "secret-org/secret-repo") -> secretRepo),
                   commit = 13
                 )
      uploadId  = uploadIdOf(created._1)
      anonResp <- runFinalize(
                    ViewerContext(RequestIdentity.Anonymous, RepoAccess.publicOnly),
                    uploadId
                  )
      anonDirect <- {
        val asked   = Ref.unsafe[IO, List[(String, String)]](Nil)
        val harness = new ApiHarness(database, objects, gheRepositories = Ghe(Map.empty, asked))
        harness.resources.use { resources =>
          runZio(
            IngestResolver
              .finalizeIndexUpload(FinalizeIndexUploadArgs(uploadId), Env.live(resources))
              .run
              .provideEnvironment(
                ZEnvironment(ViewerContext(RequestIdentity.Anonymous, RepoAccess.publicOnly))
              )
              .either
          )
        }
      }
      otherHumanResp <- runFinalize(human("ghu_stranger"), uploadId)
      otherBearer    <- runFinalize(bearer("wrong-token"), uploadId)
      missingResp    <- runFinalize(human("ghu_stranger"), java.util.UUID.randomUUID().toString)
    } yield {
      val anonMsg   = anonResp.errors.map(_.toString).mkString
      val humanMsg  = otherHumanResp.errors.map(_.toString).mkString
      val bearerMsg = otherBearer.errors.map(_.toString).mkString
      val missMsg   = missingResp.errors.map(_.toString).mkString
      expect.all(
        anonResp.errors.nonEmpty,
        !anonMsg.contains("secret-org"),
        anonDirect.left.exists(_.getMessage.contains("uploads need a credential")),
        !humanMsg.contains("secret-org"),
        !humanMsg.contains("secret-repo"),
        !bearerMsg.contains("secret-org"),
        !bearerMsg.contains("secret-repo"),
        humanMsg == missMsg,
        bearerMsg == missMsg
      )
    }
  }
}
