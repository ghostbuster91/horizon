package horizon.api

import java.time.Instant
import java.util.Date

import caliban.{CalibanError, GraphQLRequest, GraphQLResponse}
import cats.effect.{IO, Ref}
import cats.syntax.all.*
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
  SyncDesignation,
  SyncRepositories,
  SyncRepository,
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

  private val database = TestPostgres.migrated("api_upload_visibility")
  private val objects  = InMemoryObjectStore.unsafeCreate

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
      declaredDefaultBranch: String = "main",
      sync: SyncRepositories[IO] = SyncRepositories.disabled,
      dependencies: Option[String] = None,
      untrackedPaths: Option[String] = None
  ): IO[(GraphQLResponse[CalibanError], List[(String, String)])] =
    Ref.of[IO, List[(String, String)]](Nil).flatMap { asked =>
      val harness = new ApiHarness(
        database,
        objects,
        gheRepositories = Ghe(answers, asked),
        syncRepositories = sync
      )
      val ghe = gheToken.fold("")(token => s""", gheToken: "$token"""") +
        dependencies.fold("")(list => s", dependencies: $list") +
        untrackedPaths.fold("")(list => s", untrackedPaths: $list")
      val mutation =
        s"""mutation {
           |  createIndexUpload(input: {
           |    repo: { org: "$org", name: "$name", defaultBranch: "$declaredDefaultBranch" },
           |    commitSha: "${Rows.sha(commit)}", ref: "$ref", kind: $kind,
           |    sizeBytes: 100$ghe
           |  }) { uploadId }
           |}""".stripMargin
      harness.resources
        .map(_.copy(gheActionsOidc = oidc))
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
          defaultBranch = "main",
          ownerId = ApiHarness.ownerIdOf("acme")
        )
      theirs =
        GheRepository(
          GheRepoId(802L),
          "acme/handed-over",
          Visibility.Public,
          canPush = false,
          defaultBranch = "main",
          ownerId = ApiHarness.ownerIdOf("acme")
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
                 defaultBranch = "trunk",
                 ownerId = ApiHarness.ownerIdOf("acme")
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
      defaultBranch = "main",
      ownerId = ApiHarness.ownerIdOf("acme")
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
      defaultBranch = "trunk",
      ownerId = ApiHarness.ownerIdOf("acme")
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
      defaultBranch = "main",
      ownerId = ApiHarness.ownerIdOf("acme")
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
      defaultBranch = "main",
      ownerId = ApiHarness.ownerIdOf("acme")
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
      uploadId: String,
      sync: SyncRepositories[IO] = SyncRepositories.disabled
  ): IO[GraphQLResponse[CalibanError]] = {
    val asked   = Ref.unsafe[IO, List[(String, String)]](Nil)
    val harness = new ApiHarness(
      database,
      objects,
      gheRepositories = Ghe(Map.empty, asked),
      syncRepositories = sync
    )
    val query = s"""mutation { finalizeIndexUpload(uploadId: "$uploadId") { id } }"""
    harness.resources
      .map(_.copy(gheActionsOidc = oidc))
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

  /** `(has_dependency_list, staged name@version:scope, sorted)` of the upload of `commit`. */
  private def stagedDependencies(commit: Int): IO[Option[(Boolean, List[String])]] =
    IO(
      database.withConnection { connection =>
        connection
          .query(
            s"""SELECT iu.has_dependency_list,
                       coalesce(string_agg(d.name || '@' || d.version || ':' || coalesce(d.scope, '-'), ' ' ORDER BY d.name, d.version), '')
                  FROM index_upload iu
                  LEFT JOIN index_upload_dependency d ON d.upload_id = iu.id
                 WHERE iu.commit_sha = '${Rows.sha(commit)}'
                 GROUP BY iu.has_dependency_list"""
          )(r => (r.getBoolean(1), r.getString(2).split(' ').toList.filter(_.nonEmpty)))
          .headOption
      }
    )

  test("an upload's dependency list is staged with it, and no list stays apart from an empty one") {
    val token  = (commit: Int) => bearer(actionsToken("acme/deps", "internal", 951L, commit))
    val listed =
      // slf4j twice, as two projects of one build list it: the shipping scope stands.
      """[{ name: "maven/org.slf4j/slf4j-api", version: "2.0.9", scope: TEST },
           { name: "maven/org.apache.logging.log4j/log4j-core", version: "2.14.1" },
           { name: "maven/org.slf4j/slf4j-api", version: "2.0.9", scope: COMPILE }]"""
    for {
      withList <- create(token(961), "acme", "deps", commit = 961, dependencies = Some(listed))
      empty    <- create(token(962), "acme", "deps", commit = 962, dependencies = Some("[]"))
      none     <- create(token(963), "acme", "deps", commit = 963)
      bad      <- create(
               token(964),
               "acme",
               "deps",
               commit = 964,
               dependencies = Some("""[{ name: "maven/org.example/x", version: "." }]""")
             )
      staged <- List(961, 962, 963, 964).traverse(stagedDependencies)
    } yield expect.all(
      withList._1.errors.isEmpty,
      empty._1.errors.isEmpty,
      none._1.errors.isEmpty,
      bad._1.errors.nonEmpty,
      staged == List(
        Some(
          true -> List(
            "maven/org.apache.logging.log4j/log4j-core@2.14.1:-",
            "maven/org.slf4j/slf4j-api@2.0.9:compile"
          )
        ),
        Some(true  -> Nil),
        Some(false -> Nil),
        // Refused before anything is written.
        None
      )
    )
  }

  /** The `untracked_paths` staged for the upload of `commit`, sorted; `None` for no upload. */
  private def stagedUntracked(commit: Int): IO[Option[Option[List[String]]]] =
    IO(
      database.withConnection { connection =>
        connection
          .query(
            s"""SELECT array_to_string(untracked_paths, ' ')
                  FROM index_upload WHERE commit_sha = '${Rows.sha(commit)}'"""
          )(r => Option(r.getString(1)).map(_.split(' ').toList.filter(_.nonEmpty).sorted))
          .headOption
      }
    )

  test("an upload's untracked paths are staged with it, and none sent stays apart from empty") {
    val token = (commit: Int) => bearer(actionsToken("acme/gen", "internal", 952L, commit))
    for {
      listed <- create(
                  token(971),
                  "acme",
                  "gen",
                  commit = 971,
                  untrackedPaths =
                    Some("""["target/Gen.java", "target/Gen.java", "b/Other.java"]""")
                )
      empty  <- create(token(972), "acme", "gen", commit = 972, untrackedPaths = Some("[]"))
      none   <- create(token(973), "acme", "gen", commit = 973)
      bad    <- create(token(974), "acme", "gen", commit = 974, untrackedPaths = Some("""[""]"""))
      staged <- List(971, 972, 973, 974).traverse(stagedUntracked)
    } yield expect.all(
      listed._1.errors.isEmpty,
      empty._1.errors.isEmpty,
      none._1.errors.isEmpty,
      bad._1.errors.nonEmpty,
      staged == List(
        Some(Some(List("b/Other.java", "target/Gen.java"))),
        Some(Some(Nil)),
        Some(None),
        None
      )
    )
  }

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
        defaultBranch = "main",
        ownerId = ApiHarness.ownerIdOf("acme")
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
          defaultBranch = "main",
          ownerId = ApiHarness.ownerIdOf("acme")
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
        defaultBranch = "main",
        ownerId = ApiHarness.ownerIdOf("secret-org")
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

  /** GHE asked as Horizon's two Apps (ADR 0029). As the sync App: `acme/sync` is `acme`'s
    * sync repository, GHE's 990, with `main` its default branch, unless `answer` says
    * otherwise. As the reader App: `targets`, by `owner/name`. Each question is recorded as
    * `sync owner/name` or `reader owner/name`; `failing` makes GHE unreachable for the one,
    * `readerFailing` for the other.
    */
  private final class Sync(
      asked: Ref[IO, List[String]],
      targets: Map[String, GheRepository] = Map.empty,
      answer: SyncDesignation = SyncDesignation.Designated(SyncFixture),
      failing: Boolean = false,
      readerFailing: Boolean = false
  ) extends SyncRepositories[IO] {
    override def designation(owner: String, name: String): IO[SyncDesignation] =
      asked.update(_ :+ s"sync $owner/$name") *>
        (if failing then IO.raiseError(RuntimeException("connection refused"))
         else IO.pure(answer))

    override def describe(owner: String, name: String): IO[Option[GheRepository]] =
      asked.update(_ :+ s"reader $owner/$name") *>
        (if readerFailing then IO.raiseError(RuntimeException("connection refused"))
         else IO.pure(targets.get(s"$owner/$name")))
  }

  private val SyncFixture: SyncRepository =
    SyncRepository(GheRepoId(990L), "acme/sync", ApiHarness.ownerIdOf("acme"), "main")

  /** A token for a job of `acme/sync`, GHE's 990, on its default branch, for a scheduled run. */
  private def syncToken(
      repository: String = "acme/sync",
      id: Long = 990L,
      ref: String = "refs/heads/main",
      event: String = "schedule"
  ): ViewerContext =
    bearer(actionsToken(repository, "internal", id, 1, ref, refProtected = true, event = event))

  /** `acme/<name>` as GHE describes it to the reader App. */
  private def target(
      name: String,
      id: Long,
      visibility: Visibility = Visibility.Private,
      owner: String = "acme"
  ): Map[String, GheRepository] =
    Map(
      s"acme/$name" -> GheRepository(
        GheRepoId(id),
        s"acme/$name",
        visibility,
        canPush = false,
        defaultBranch = "trunk",
        ownerId = ApiHarness.ownerIdOf(owner)
      )
    )

  test(
    "a sync repository's job uploads for another repository of its organization, as GHE describes it to the reader App"
  ) {
    // What GHE would say to a GHE token the job sent along anyway: it is never asked.
    val toTheJob = Map(
      ("ghs_sync", "acme/synced") -> GheRepository(
        GheRepoId(991L),
        "acme/synced",
        Visibility.Public,
        canPush = false,
        defaultBranch = "main",
        ownerId = ApiHarness.ownerIdOf("acme")
      )
    )
    for {
      asked  <- Ref.of[IO, List[String]](Nil)
      sync    = Sync(asked, target("synced", 991L))
      result <- create(
                  syncToken(),
                  "acme",
                  "synced",
                  toTheJob,
                  gheToken = Some("ghs_sync"),
                  // Neither the sync repository's commit nor its ref: the job's word, as an
                  // upload token's is.
                  commit = 81,
                  ref = "refs/heads/trunk",
                  sync = sync
                )
      rows    <- rowsOf(991L)
      branch  <- defaultBranchOf("acme", "synced")
      protect <- protectedUploads(81)
      // No GHE token at all: the job needs none for Horizon.
      release <- create(
                   syncToken(),
                   "acme",
                   "synced",
                   commit = 82,
                   ref = "refs/tags/v1.0.0",
                   kind = "RELEASE",
                   sync = sync
                 )
      finalized <- runFinalize(syncToken(), uploadIdOf(result._1), sync)
      questions <- asked.get
    } yield expect.all(
      result._1.errors.isEmpty,
      // The reader App's answer for the upload's repository: not the token's claim about
      // acme/sync, nor what the job's own GHE token would have been told.
      rows == List(("synced", "private", 991L)),
      branch == Some("trunk"),
      // `ref_protected` is about acme/sync's branch, not the upload's ref.
      protect == List(false),
      result._2.isEmpty && release._2.isEmpty,
      release._1.errors.isEmpty,
      // Authorized, and so told what is actually wrong: nothing was PUT.
      errorsOf(finalized).contains("no object was ever uploaded"),
      questions.toSet == Set("sync acme/sync", "reader acme/synced"),
      // Finalizing does not describe the repository again.
      questions.count(_ == "reader acme/synced") == 2
    )
  }

  /** `create` for `acme/<name>` by `viewer`, with GHE answering Horizon's Apps as `Sync`
    * does; returns the errors, what the Apps were asked, and the row's visibility.
    */
  private def refused(
      viewer: ViewerContext,
      name: String,
      targets: Map[String, GheRepository] = Map.empty,
      answer: SyncDesignation = SyncDesignation.Designated(SyncFixture),
      failing: Boolean = false,
      readerFailing: Boolean = false,
      enabled: Boolean = true
  ): IO[(String, List[String], Option[String])] =
    for {
      asked  <- Ref.of[IO, List[String]](Nil)
      result <- create(
                  viewer,
                  "acme",
                  name,
                  commit = 83,
                  sync =
                    if enabled then Sync(asked, targets, answer, failing, readerFailing)
                    else SyncRepositories.disabled
                )
      questions <- asked.get
      recorded  <- visibilityOf("acme", name)
    } yield (errorsOf(result._1), questions, recorded)

  test("a job of another organization's repository is refused before GHE is asked anything") {
    refused(syncToken(repository = "other-org/sync"), "foreign", target("foreign", 992L)).map {
      (errors, questions, recorded) =>
        expect.all(
          errors.contains("not of its organization"),
          questions.isEmpty,
          recorded.isEmpty
        )
    }
  }

  test("a pull request's job in a sync repository is refused before GHE is asked anything") {
    (
      refused(syncToken(ref = "refs/pull/3/merge", event = "pull_request"), "pulled"),
      refused(syncToken(event = "pull_request_target"), "pulled-target")
    ).tupled.map { (pull, target) =>
      expect.all(
        pull._1.contains("pull_request job"),
        target._1.contains("pull_request_target job"),
        pull._2.isEmpty && target._2.isEmpty,
        pull._3.isEmpty && target._3.isEmpty
      )
    }
  }

  test("a sync repository's job off its default branch is refused, and its target is not asked") {
    refused(syncToken(ref = "refs/heads/feature"), "branched", target("branched", 993L)).map {
      (errors, questions, recorded) =>
        expect.all(
          errors.contains("only a sync repository's default branch (refs/heads/main)"),
          questions == List("sync acme/sync"),
          recorded.isEmpty
        )
    }
  }

  test(
    "a repository the sync App is not installed on, or installed on everything with, is no sync repository"
  ) {
    (
      refused(syncToken(), "uninstalled", answer = SyncDesignation.NotInstalled),
      refused(syncToken(), "everything", answer = SyncDesignation.AllRepositories),
      refused(syncToken(), "no-app", enabled = false)
    ).tupled.map { (uninstalled, everything, noApp) =>
      expect.all(
        uninstalled._1.contains("not a sync repository"),
        everything._1.contains("installed on all"),
        noApp._1.contains("has no GHE Apps"),
        List(uninstalled, everything).forall(_._2 == List("sync acme/sync")),
        List(uninstalled, everything, noApp).forall(_._3.isEmpty)
      )
    }
  }

  test("a token minted for a repository that no longer has its name is no sync repository's") {
    refused(syncToken(id = 999L), "renamed-sync").map { (errors, questions, recorded) =>
      expect.all(
        errors.contains("used to be named acme/sync"),
        questions == List("sync acme/sync"),
        recorded.isEmpty
      )
    }
  }

  test("a sync repository's upload is refused whenever GHE cannot answer, and records nothing") {
    (
      refused(syncToken(), "app-down", failing = true),
      refused(syncToken(), "reader-down", target("reader-down", 996L), readerFailing = true),
      // The reader App is not installed on it, or it does not exist.
      refused(syncToken(), "unseen")
    ).tupled.map { (appDown, readerDown, unseen) =>
      expect.all(
        appDown._1.contains("could not ask GHE whether acme/sync is a sync repository"),
        readerDown._1.contains("could not ask GHE about acme/reader-down"),
        unseen._1.contains("Horizon's reader App cannot see it"),
        List(appDown, readerDown, unseen).forall(_._3.isEmpty)
      )
    }
  }

  test("a repository GHE puts in another organization is not covered, whatever its name says") {
    refused(syncToken(), "moved", target("moved", 994L, owner = "other-org")).map {
      (errors, _, recorded) =>
        expect.all(errors.contains("is not of its organization"), recorded.isEmpty)
    }
  }

  test("a sync repository's job off its default branch cannot finalize an upload") {
    for {
      asked     <- Ref.of[IO, List[String]](Nil)
      sync       = Sync(asked, target("finalized-sync", 995L))
      created   <- create(syncToken(), "acme", "finalized-sync", commit = 84, sync = sync)
      uploadId   = uploadIdOf(created._1)
      offBranch <- runFinalize(syncToken(ref = "refs/heads/feature"), uploadId, sync)
      otherOrg  <- runFinalize(syncToken(repository = "other-org/sync"), uploadId, sync)
      noApp     <- runFinalize(syncToken(), uploadId)
    } yield expect.all(
      created._1.errors.isEmpty,
      errorsOf(offBranch).contains("upload not found or not authorized"),
      errorsOf(otherOrg).contains("upload not found or not authorized"),
      errorsOf(noApp).contains("upload not found or not authorized")
    )
  }

  /** Runs `isIndexed` for `org/name` as `viewer`; returns the answer, or the errors. */
  private def isIndexed(
      viewer: ViewerContext,
      org: String,
      name: String,
      commit: Int,
      ref: String = "refs/heads/main",
      kind: String = "BRANCH_HEAD",
      answers: Map[(String, String), GheRepository] = Map.empty,
      gheToken: Option[String] = None,
      sync: SyncRepositories[IO] = SyncRepositories.disabled
  ): IO[Either[String, Boolean]] = {
    val asked   = Ref.unsafe[IO, List[(String, String)]](Nil)
    val harness = new ApiHarness(
      database,
      objects,
      gheRepositories = Ghe(answers, asked),
      syncRepositories = sync
    )
    val ghe   = gheToken.fold("")(token => s""", gheToken: "$token"""")
    val query =
      s"""query {
         |  isIndexed(input: {
         |    repo: { owner: "$org", name: "$name" },
         |    commitSha: "${Rows.sha(commit)}", ref: "$ref", kind: $kind$ghe
         |  })
         |}""".stripMargin
    harness.resources
      .map(_.copy(gheActionsOidc = oidc))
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
      .map(response =>
        if response.errors.nonEmpty then Left(errorsOf(response))
        else Right(response.data.toString.contains("\"isIndexed\":true"))
      )
  }

  /** A repository row GHE's `id` is, with `snapshots` of it: `(commit, ref, kind, status)`. */
  private def indexedRepo(
      name: String,
      id: Option[Long],
      snapshots: (Int, String, String, String)*
  ): IO[Unit] =
    IO(database.withConnection { connection =>
      val rows   = Rows(connection)
      val repoId = rows.repo("acme", name)
      id.foreach(gheId =>
        connection.exec("UPDATE repo SET ghe_repo_id = ? WHERE id = ?", gheId, repoId)
      )
      snapshots.foreach((commit, ref, kind, status) =>
        rows.snapshot(repoId, Rows.sha(commit), kind = kind, status = status, ref = ref)
      )
    })

  test("isIndexed answers whether exactly this upload's snapshot is there and ready (ADR 0030)") {
    val tag                                                 = "refs/tags/v1.0.0"
    def token(commit: Int, ref: String = "refs/heads/main") =
      bearer(actionsToken("acme/indexed", "internal", 1101L, commit, ref))
    for {
      _ <- indexedRepo(
             "indexed",
             Some(1101L),
             (90, "refs/heads/main", "branch_head", "ready"),
             (91, "refs/heads/main", "branch_head", "failed"),
             (92, "refs/heads/main", "branch_head", "ingesting")
           )
      ready <- isIndexed(token(90), "acme", "indexed", 90)
      // The same commit, tagged: its release has still to be uploaded.
      tagged   <- isIndexed(token(90, tag), "acme", "indexed", 90, ref = tag, kind = "RELEASE")
      failed   <- isIndexed(token(91), "acme", "indexed", 91)
      inFlight <- isIndexed(token(92), "acme", "indexed", 92)
      never    <- isIndexed(token(93), "acme", "indexed", 93)
    } yield expect.all(
      ready == Right(true),
      tagged == Right(false),
      failed == Right(false),
      inFlight == Right(false),
      never == Right(false)
    )
  }

  test("isIndexed is authorized as the upload would be, and answers nothing to anyone else") {
    for {
      _           <- indexedRepo("guarded", Some(1102L), (94, "refs/heads/main", "branch_head", "ready"))
      otherCommit <- isIndexed(
                       bearer(actionsToken("acme/guarded", "internal", 1102L, 95)),
                       "acme",
                       "guarded",
                       94
                     )
      otherRepo <- isIndexed(
                     bearer(actionsToken("acme/elsewhere", "internal", 1103L, 94)),
                     "acme",
                     "guarded",
                     94
                   )
      notAToken <- isIndexed(bearer("not-a-token"), "acme", "guarded", 94)
      anonymous <- isIndexed(
                     ViewerContext(RequestIdentity.Anonymous, RepoAccess.publicOnly),
                     "acme",
                     "guarded",
                     94
                   )
    } yield expect.all(
      otherCommit.left.exists(_.contains("is for commit")),
      otherRepo.left.exists(_.contains("not authorized to upload for acme/guarded")),
      notAToken.left.exists(_.contains("not authorized to upload for acme/guarded")),
      anonymous.isLeft
    )
  }

  test("isIndexed finds the repository by GHE's id, and by name only for a row without one") {
    for {
      // A row GHE's 1104 used to be filed under this name; the token is for 1105.
      _      <- indexedRepo("handed-on", Some(1104L), (96, "refs/heads/main", "branch_head", "ready"))
      _      <- indexedRepo("unnamed", None, (97, "refs/heads/main", "branch_head", "ready"))
      handed <- isIndexed(
                  bearer(actionsToken("acme/handed-on", "internal", 1105L, 96)),
                  "acme",
                  "handed-on",
                  96
                )
      byName <- isIndexed(
                  bearer(actionsToken("acme/unnamed", "internal", 1106L, 97)),
                  "acme",
                  "unnamed",
                  97
                )
    } yield expect.all(handed == Right(false), byName == Right(true))
  }

  test("isIndexed takes an upload token with its GHE token, and a sync repository's job") {
    for {
      _ <-
        indexedRepo("token-checked", Some(1107L), (98, "refs/heads/main", "branch_head", "ready"))
      rowId <- IO(
                 database
                   .withConnection(
                     _.query("SELECT id FROM repo WHERE ghe_name = 'token-checked'")(_.getLong(1))
                   )
                   .head
               )
      secret <- uploadToken(rowId)
      answer  = GheRepository(
                 GheRepoId(1107L),
                 "acme/token-checked",
                 Visibility.Internal,
                 canPush = false,
                 defaultBranch = "main",
                 ownerId = ApiHarness.ownerIdOf("acme")
               )
      byToken <- isIndexed(
                   bearer(secret),
                   "acme",
                   "token-checked",
                   98,
                   answers = Map(("ghp_ci", "acme/token-checked") -> answer),
                   gheToken = Some("ghp_ci")
                 )
      asked  <- Ref.of[IO, List[String]](Nil)
      bySync <- isIndexed(
                  syncToken(),
                  "acme",
                  "token-checked",
                  98,
                  sync = Sync(asked, Map("acme/token-checked" -> answer))
                )
    } yield expect.all(byToken == Right(true), bySync == Right(true))
  }

  // ADR 0050: a job marks a branch's snapshot as a release, without an index.

  /** Runs `markRelease` for `acme/<name>` as `viewer`; returns the answer, or the errors. */
  private def markRelease(
      viewer: ViewerContext,
      name: String,
      commit: Int,
      ref: String,
      claim: String = """version: "2.0.0""""
  ): IO[Either[String, Boolean]] = {
    val harness = new ApiHarness(database, objects)
    val query   =
      s"""mutation {
         |  markRelease(input: {
         |    repo: { owner: "acme", name: "$name" },
         |    commitSha: "${Rows.sha(commit)}", ref: "$ref", $claim
         |  })
         |}""".stripMargin
    harness.resources
      .map(_.copy(gheActionsOidc = oidc))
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
      .map(response =>
        if response.errors.nonEmpty then Left(errorsOf(response))
        else Right(response.data.toString.contains("\"markRelease\":true"))
      )
  }

  /** A repository GHE's `id` is, with `ready` heads that each provide `core` at 2.0.0:
    * `(commit, ref)`.
    */
  private def releasable(name: String, id: Long, heads: (Int, String)*): IO[Unit] =
    IO(database.withConnection { connection =>
      val rows   = Rows(connection)
      val repoId = rows.repo("acme", name)
      val _      = connection.exec("UPDATE repo SET ghe_repo_id = ? WHERE id = ?", id, repoId)
      val core   = rows.pkg(s"maven/com.acme/$name-core", "2.0.0")
      heads.foreach { (commit, ref) =>
        rows.provides(core, rows.snapshot(repoId, Rows.sha(commit), ref = ref))
      }
    })

  private def releaseRefs(name: String): IO[List[(String, Option[String])]] =
    IO(database.withConnection { connection =>
      connection
        .query(
          """SELECT s.ref, s.release_ref FROM snapshot s JOIN repo r ON r.id = s.repo_id
              WHERE r.ghe_name = ? ORDER BY s.id""",
          name
        )(r => (r.getString(1), Option(r.getString(2))))
        .toList
    })

  test(
    "a tag's job marks the commit's branch snapshot as its release, and isIndexed then says so"
  ) {
    val tag                             = "refs/tags/v2.0.0"
    def token(ref: String, commit: Int) =
      bearer(actionsToken("acme/marked", "internal", 1201L, commit, ref))
    for {
      _ <- releasable("marked", 1201L, (120, "refs/heads/main"), (121, "refs/heads/feature"))
      // The index has to back the mark: another version is not what this commit carries.
      wrongVersion <- markRelease(token(tag, 120), "marked", 120, tag, """version: "9.9.9"""")
      before       <- isIndexed(token(tag, 120), "acme", "marked", 120, ref = tag, kind = "RELEASE")
      marked       <- markRelease(
                  token(tag, 120),
                  "marked",
                  120,
                  tag,
                  """packages: [{ name: "maven/com.acme/marked-core", version: "2.0.0" }]"""
                )
      after <- isIndexed(token(tag, 120), "acme", "marked", 120, ref = tag, kind = "RELEASE")
      // The tag's job may mark any branch's head, not only the default branch's.
      other      = "refs/tags/v2.0.0-rc1"
      onFeature <- markRelease(token(other, 121), "marked", 121, other)
      // A claim says what the release publishes one way, and says something.
      neither <- markRelease(token(tag, 120), "marked", 120, tag, "gheToken: null")
      empty   <- markRelease(token(tag, 120), "marked", 120, tag, "packages: []")
      refs    <- releaseRefs("marked")
    } yield expect.all(
      wrongVersion == Right(false),
      before == Right(false),
      marked == Right(true),
      after == Right(true),
      onFeature == Right(true),
      neither.left.exists(_.contains("its one version")),
      empty.left.exists(_.contains("packages is empty")),
      refs == List(("refs/heads/main", Some(tag)), ("refs/heads/feature", Some(other)))
    )
  }

  test(
    "the default branch's job marks its own head under a tag it names, and no other branch does"
  ) {
    val tag                                                     = "refs/tags/v2.0.0"
    def token(ref: String, commit: Int, event: String = "push") =
      bearer(actionsToken("acme/marked-default", "internal", 1202L, commit, ref, event = event))
    for {
      _ <- releasable(
             "marked-default",
             1202L,
             (130, "refs/heads/main"),
             (131, "refs/heads/feature")
           )
      // Its token names the branch and nothing of a tag, so the tag is the job's word.
      fromMain <- markRelease(token("refs/heads/main", 130), "marked-default", 130, tag)
      // Another branch's head is not read across repositories, and a mark would make it so.
      fromFeature <-
        markRelease(token("refs/heads/feature", 131), "marked-default", 131, "refs/tags/v2.1.0")
      // Nor may the default branch's job mark a commit it did not run for.
      otherCommit <-
        markRelease(token("refs/heads/main", 130), "marked-default", 131, "refs/tags/v2.1.0")
      // A branch that names itself is not naming a tag.
      asBranch <- markRelease(
                    token("refs/heads/feature", 131),
                    "marked-default",
                    131,
                    "refs/heads/feature"
                  )
      pullRequest <- markRelease(
                       token("refs/pull/7/merge", 131, event = "pull_request"),
                       "marked-default",
                       131,
                       "refs/tags/v2.1.0"
                     )
      anonymous <- markRelease(
                     ViewerContext(RequestIdentity.Anonymous, RepoAccess.publicOnly),
                     "marked-default",
                     130,
                     tag
                   )
      refs <- releaseRefs("marked-default")
    } yield expect.all(
      fromMain == Right(true),
      fromFeature.left.exists(_.contains("not authorized")),
      otherCommit.left.exists(_.contains("not authorized")),
      asBranch.left.exists(_.contains("names the release's tag")),
      pullRequest.isLeft,
      anonymous.isLeft,
      refs == List(("refs/heads/main", Some(tag)), ("refs/heads/feature", None))
    )
  }
}
