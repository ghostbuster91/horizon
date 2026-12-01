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
import horizon.db.{Jdbc, Rows, TestPostgres, Visibility}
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

  private def actionsToken(repository: String, visibility: String): String = {
    val claims = JWTClaimsSet
      .Builder()
      .issuer(issuer)
      .audience(audience)
      .subject(s"repo:$repository:ref:refs/heads/main")
      .claim("repository", repository)
      .claim("repository_visibility", visibility)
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
      commit: Int
  ): IO[(GraphQLResponse[CalibanError], List[(String, String)])] =
    Ref.of[IO, List[(String, String)]](Nil).flatMap { asked =>
      val harness  = new ApiHarness(database, objects, gheRepositories = Ghe(answers, asked))
      val ghe      = gheToken.fold("")(token => s""", gheToken: "$token"""")
      val mutation =
        s"""mutation {
           |  createIndexUpload(input: {
           |    repo: { org: "$org", name: "$name", defaultBranch: "main" },
           |    commitSha: "${Rows.sha(commit)}", ref: "refs/heads/main", kind: BRANCH_HEAD,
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

  private def uploadToken(repoId: Long): IO[String] =
    horizon.db.Sessions
      .single(database.config)
      .use(UploadTokens.sql(_).issue("jenkins", List(horizon.scip.RepoId(repoId)), None))
      .map(_._2)

  test("an Actions upload records the token's signed repository_visibility, and GHE is not asked") {
    for {
      first       <- create(bearer(actionsToken("acme/oidc", "public")), "acme", "oidc", commit = 1)
      afterFirst  <- visibilityOf("acme", "oidc")
      second      <- create(bearer(actionsToken("acme/oidc", "private")), "acme", "oidc", commit = 2)
      afterSecond <- visibilityOf("acme", "oidc")
    } yield expect.all(
      first._1.errors.isEmpty,
      afterFirst == Some("public"),
      second._1.errors.isEmpty,
      afterSecond == Some("private"),
      first._2.isEmpty && second._2.isEmpty
    )
  }

  test("an upload-token upload records what GHE answers for the GHE token it brings") {
    for {
      id     <- IO(database.withConnection(Rows(_).repo("acme", "jenkins", "private")))
      secret <- uploadToken(id)
      answer  = GheRepository("acme/jenkins", Visibility.Internal, canPush = false)
      result <- create(
                  bearer(secret),
                  "acme",
                  "jenkins",
                  Map(("ghp_jenkins", "acme/jenkins") -> answer),
                  gheToken = Some("ghp_jenkins"),
                  commit = 3
                )
      recorded <- visibilityOf("acme", "jenkins")
    } yield expect.all(
      result._1.errors.isEmpty,
      result._2 == List("ghp_jenkins" -> "acme/jenkins"),
      recorded == Some("internal")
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
    val answer = GheRepository("acme/forged", Visibility.Public, canPush = true)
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
    val answer = GheRepository("acme/manual", Visibility.Private, canPush = true)
    for {
      result <- create(
                  human("ghu_alice"),
                  "acme",
                  "manual",
                  Map(("ghu_alice", "acme/manual") -> answer),
                  commit = 7
                )
      recorded <- visibilityOf("acme", "manual")
    } yield expect.all(
      result._1.errors.isEmpty,
      result._2 == List("ghu_alice" -> "acme/manual"),
      recorded == Some("private")
    )
  }

  test("a signed-in human who can only read the repository may not upload for it") {
    val answer = GheRepository("acme/readonly", Visibility.Public, canPush = false)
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
    val answer = GheRepository("acme/renamed", Visibility.Public, canPush = true)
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

  test(
    "finalizeIndexUpload rejects anonymous callers before lookup and never leaks private repo names"
  ) {
    val secretRepo                                                                              = GheRepository("secret-org/secret-repo", Visibility.Private, canPush = true)
    def runFinalize(viewer: ViewerContext, uploadId: String): IO[GraphQLResponse[CalibanError]] = {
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

    for {
      created <- create(
                   human("ghu_owner"),
                   "secret-org",
                   "secret-repo",
                   Map(("ghu_owner", "secret-org/secret-repo") -> secretRepo),
                   commit = 13
                 )
      uploadId = created._1.data.toString
                   .split("uploadId\":\"")
                   .drop(1)
                   .head
                   .takeWhile(_ != '"')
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
