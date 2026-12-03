package horizon.auth

import java.security.KeyPairGenerator
import java.security.interfaces.{RSAPrivateKey, RSAPublicKey}
import java.time.Instant
import java.util.Base64

import scala.concurrent.duration.*

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.SignedJWT
import io.circe.Json
import io.circe.syntax.*
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.headers.Authorization
import org.http4s.{AuthScheme, Credentials, HttpApp, Method, Request, Response, Status, Uri}
import weaver.SimpleIOSuite

import horizon.db.{GheRepoId, Visibility}

/** ADR 0029: Horizon's App, its key and JWT, and GHE's answer, asked as the App, to whether
  * a repository is a sync repository. GHE is stubbed at the HTTP layer, as in
  * `GheRepositoriesSuite`: what is under test is what this asks and how it reads the answer.
  */
object SyncRepositoriesSuite extends SimpleIOSuite {

  private val apiBase = Uri.unsafeFromString("https://ghe.example.com/api/v3")

  private val (publicKey, privateKey) = {
    val generator = KeyPairGenerator.getInstance("RSA")
    generator.initialize(2048)
    val pair = generator.generateKeyPair()
    (pair.getPublic.asInstanceOf[RSAPublicKey], pair.getPrivate.asInstanceOf[RSAPrivateKey])
  }

  private def pem(label: String, der: Array[Byte]): String =
    s"-----BEGIN $label-----\n${Base64.getMimeEncoder.encodeToString(der)}\n-----END $label-----\n"

  private val pkcs8: String = pem("PRIVATE KEY", privateKey.getEncoded)

  /** What GHE's App settings page hands out. */
  private val pkcs1: String =
    pem(
      "RSA PRIVATE KEY",
      PrivateKeyInfo.getInstance(privateKey.getEncoded).parsePrivateKey().toASN1Primitive.getEncoded
    )

  private val app: GheAppConfig = GheAppConfig("1234", privateKey)

  pureTest("the App's key reads from PKCS#1, PKCS#8, and newlines escaped as \\n") {
    expect.all(
      GheAppConfig.fromPem("1234", pkcs1).map(_.privateKey) == Right(privateKey),
      GheAppConfig.fromPem("1234", pkcs8).map(_.privateKey) == Right(privateKey),
      GheAppConfig.fromPem("1234", pkcs1.replace("\n", "\\n")).map(_.privateKey) ==
        Right(privateKey)
    )
  }

  pureTest("a key that is not one is refused without quoting it, and so is an id that is not") {
    val garbled = pkcs1.replace("MII", "!!!")
    val errors  = List(
      GheAppConfig.fromPem("1234", "not a key"),
      GheAppConfig.fromPem("1234", garbled),
      GheAppConfig.fromPem("1234", pem("RSA PRIVATE KEY", Array[Byte](1, 2, 3))),
      GheAppConfig.fromPem("my-app", pkcs1)
    )
    expect.all(
      errors.forall(_.isLeft),
      errors.forall(_.left.forall(!_.contains("MII"))),
      !app.toString.contains(privateKey.getModulus.toString)
    )
  }

  pureTest("the App's JWT is RS256, issued by the App, backdated a minute, and short-lived") {
    val now    = Instant.parse("2026-12-03T12:00:00Z")
    val jwt    = SignedJWT.parse(GheAppJwt.sign(app, now))
    val claims = jwt.getJWTClaimsSet
    expect.all(
      jwt.verify(RSASSAVerifier(publicKey)),
      jwt.getHeader.getAlgorithm == JWSAlgorithm.RS256,
      claims.getIssuer == "1234",
      claims.getIssueTime.toInstant == now.minusSeconds(60),
      claims.getExpirationTime.toInstant == now.plusSeconds(9 * 60)
    )
  }

  /** How GHE answers the three questions about `acme/sync`. */
  private final case class Answers(
      installation: Option[String] = Some("selected"),
      tokenStatus: Status = Status.Created,
      installationStatus: Status = Status.Ok,
      readerInstalled: Boolean = true
  )

  /** The reader App: another App, which signs with its own id. */
  private val reader: GheAppConfig = GheAppConfig("5678", privateKey)

  private val apps: SyncApps = SyncApps(sync = app, reader = reader)

  private def isAppJwt(request: Request[IO], appId: String = "1234"): Boolean =
    request.headers.get[Authorization].exists {
      case Authorization(Credentials.Token(AuthScheme.Bearer, token)) =>
        Either
          .catchNonFatal(SignedJWT.parse(token))
          .exists(jwt =>
            jwt.verify(RSASSAVerifier(publicKey)) && jwt.getJWTClaimsSet.getIssuer == appId
          )
      case _ => false
    }

  private def bearer(request: Request[IO]): Option[String] =
    request.headers.get[Authorization].collect {
      case Authorization(Credentials.Token(AuthScheme.Bearer, token)) => token
    }

  /** GHE, recording each request as `METHOD path`. */
  private def ghe(answers: Answers, seen: Ref[IO, List[String]]): Client[IO] =
    Client.fromHttpApp(HttpApp[IO] { request =>
      val path = request.uri.path.renderString
      seen.update(_ :+ s"${request.method} $path") *> {
        (request.method, path) match {
          case (Method.GET, "/api/v3/repos/acme/sync/installation") if isAppJwt(request) =>
            if answers.installationStatus != Status.Ok then
              IO.pure(Response[IO](answers.installationStatus))
            else
              IO.pure(
                answers.installation.fold(Response[IO](Status.NotFound))(selection =>
                  Response[IO](Status.Ok).withEntity(
                    Json.obj(
                      "id"                   -> 77.asJson,
                      "app_id"               -> 1234.asJson,
                      "account"              -> Json.obj("id" -> 9.asJson, "login" -> "acme".asJson),
                      "repository_selection" -> selection.asJson
                    )
                  )
                )
              )
          case (Method.POST, "/api/v3/app/installations/77/access_tokens") if isAppJwt(request) =>
            request.as[Json].map { body =>
              val limited = body.hcursor.get[List[String]]("repositories") == Right(List("sync"))
              if !limited then Response[IO](Status.BadRequest)
              else if answers.tokenStatus != Status.Created then Response[IO](answers.tokenStatus)
              else
                Response[IO](Status.Created).withEntity(Json.obj("token" -> "ghs_install".asJson))
            }
          case (Method.GET, "/api/v3/repos/acme/sync") if bearer(request).contains("ghs_install") =>
            IO.pure(
              Response[IO](Status.Ok).withEntity(
                Json.obj(
                  "id"             -> 501.asJson,
                  "full_name"      -> "acme/sync".asJson,
                  "owner"          -> Json.obj("id" -> 9.asJson),
                  "visibility"     -> "internal".asJson,
                  "default_branch" -> "trunk".asJson
                )
              )
            )
          case (Method.GET, "/api/v3/repos/acme/widgets/installation")
              if isAppJwt(request, "5678") && answers.readerInstalled =>
            IO.pure(
              Response[IO](Status.Ok).withEntity(
                Json.obj("id" -> 88.asJson, "repository_selection" -> "all".asJson)
              )
            )
          case (Method.POST, "/api/v3/app/installations/88/access_tokens")
              if isAppJwt(request, "5678") =>
            request.as[Json].map { body =>
              if body.hcursor.get[List[String]]("repositories") != Right(List("widgets")) then
                Response[IO](Status.UnprocessableEntity)
              else Response[IO](Status.Created).withEntity(Json.obj("token" -> "ghs_reader".asJson))
            }
          case (Method.GET, "/api/v3/repos/acme/widgets")
              if bearer(request).contains("ghs_reader") =>
            IO.pure(
              Response[IO](Status.Ok).withEntity(
                Json.obj(
                  "id"             -> 600.asJson,
                  "full_name"      -> "acme/widgets".asJson,
                  "owner"          -> Json.obj("id" -> 9.asJson),
                  "visibility"     -> "private".asJson,
                  "default_branch" -> "main".asJson
                )
              )
            )
          case _ => IO.pure(Response[IO](Status.NotFound))
        }
      }
    })

  private def ask(
      answers: Answers,
      name: String = "sync"
  ): IO[(Either[Throwable, SyncDesignation], List[String])] =
    Ref.of[IO, List[String]](Nil).flatMap { seen =>
      SyncRepositories
        .fromGhe(ghe(answers, seen), apiBase, apps)
        .designation("acme", name)
        .attempt
        .flatMap(result => seen.get.map(result -> _))
    }

  private val designatedSync: SyncRepository =
    SyncRepository(GheRepoId(501L), "acme/sync", GheAccountId(9L), "trunk")

  test("a repository the App is installed on, for selected repositories, is a sync repository") {
    ask(Answers()).map { (result, seen) =>
      expect.all(
        result == Right(SyncDesignation.Designated(designatedSync)),
        seen == List(
          "GET /api/v3/repos/acme/sync/installation",
          "POST /api/v3/app/installations/77/access_tokens",
          "GET /api/v3/repos/acme/sync"
        )
      )
    }
  }

  test("a repository the App is not installed on is not, and GHE is asked nothing more") {
    ask(Answers(installation = None)).map { (result, seen) =>
      expect.all(result == Right(SyncDesignation.NotInstalled), seen.size == 1)
    }
  }

  test("an App installed on all of an organization's repositories makes none a sync repository") {
    ask(Answers(installation = Some("all"))).map { (result, seen) =>
      expect.all(result == Right(SyncDesignation.AllRepositories), seen.size == 1)
    }
  }

  test("an installation GHE will not mint a token for this repository with does not include it") {
    (
      ask(Answers(tokenStatus = Status.UnprocessableEntity)),
      ask(Answers(tokenStatus = Status.NotFound))
    )
      .mapN { (unprocessable, gone) =>
        expect.all(
          unprocessable._1 == Right(SyncDesignation.NotInstalled),
          gone._1 == Right(SyncDesignation.NotInstalled)
        )
      }
  }

  test("GHE failing is an error, not an answer") {
    (
      ask(Answers(installationStatus = Status.InternalServerError)),
      ask(Answers(tokenStatus = Status.InternalServerError))
    ).mapN((installation, token) => expect(installation._1.isLeft && token._1.isLeft))
  }

  test("a name that is not a repository's is refused without asking GHE") {
    ask(Answers(), name = "..").map((result, seen) => expect(result.isLeft && seen.isEmpty))
  }

  private def describe(
      answers: Answers,
      name: String
  ): IO[(Either[Throwable, Option[GheRepository]], List[String])] =
    Ref.of[IO, List[String]](Nil).flatMap { seen =>
      SyncRepositories
        .fromGhe(ghe(answers, seen), apiBase, apps)
        .describe("acme", name)
        .attempt
        .flatMap(result => seen.get.map(result -> _))
    }

  test("the repository a sync job uploads for is described by the reader App, not the sync App") {
    describe(Answers(), "widgets").map { (result, seen) =>
      expect.all(
        result == Right(
          Some(
            GheRepository(
              GheRepoId(600L),
              "acme/widgets",
              Visibility.Private,
              false,
              "main",
              GheAccountId(9L)
            )
          )
        ),
        seen == List(
          "GET /api/v3/repos/acme/widgets/installation",
          "POST /api/v3/app/installations/88/access_tokens",
          "GET /api/v3/repos/acme/widgets"
        )
      )
    }
  }

  test("a repository the reader App is not installed on, or that does not exist, is not described") {
    (describe(Answers(readerInstalled = false), "widgets"), describe(Answers(), "missing")).mapN {
      (uninstalled, missing) =>
        expect.all(uninstalled._1 == Right(None), missing._1 == Right(None))
    }
  }

  /** A source that counts its questions, answering `answer` once `failing` is false. */
  private def counting(
      asked: Ref[IO, Int],
      failing: Ref[IO, Boolean]
  ): SyncRepositories[IO] =
    new SyncRepositories[IO] {
      def describe(owner: String, name: String): IO[Option[GheRepository]] = IO.pure(None)

      def designation(owner: String, name: String): IO[SyncDesignation] =
        asked.update(_ + 1) *> failing.get.flatMap(fails =>
          if fails then IO.raiseError(RuntimeException("GHE is down"))
          else IO.pure(SyncDesignation.Designated(designatedSync))
        )
    }

  test("an answer is kept for its TTL, whatever the name's case, and then asked again") {
    for {
      asked   <- Ref.of[IO, Int](0)
      failing <- Ref.of[IO, Boolean](false)
      cache   <- SyncRepositories.cached(counting(asked, failing), ttl = 200.millis)
      _       <- cache.designation("acme", "sync")
      _       <- cache.designation("Acme", "Sync")
      once    <- asked.get
      _       <- IO.sleep(300.millis)
      _       <- cache.designation("acme", "sync")
      twice   <- asked.get
    } yield expect.all(once == 1, twice == 2)
  }

  test("a failure is not kept: the next question asks GHE again") {
    for {
      asked   <- Ref.of[IO, Int](0)
      failing <- Ref.of[IO, Boolean](true)
      cache   <- SyncRepositories.cached(counting(asked, failing), ttl = 1.hour)
      first   <- cache.designation("acme", "sync").attempt
      _       <- failing.set(false)
      second  <- cache.designation("acme", "sync").attempt
      count   <- asked.get
    } yield expect.all(first.isLeft, second.isRight, count == 2)
  }

  test("concurrent questions about one repository share one answer") {
    for {
      asked   <- Ref.of[IO, Int](0)
      failing <- Ref.of[IO, Boolean](false)
      cache   <- SyncRepositories.cached(counting(asked, failing), ttl = 1.hour)
      _       <- List.fill(20)(cache.designation("acme", "sync")).parSequence
      count   <- asked.get
    } yield expect(count == 1)
  }

  test("without an App, no repository is a sync repository") {
    SyncRepositories.disabled
      .designation("acme", "sync")
      .map(answer => expect(answer == SyncDesignation.NoApp))
  }

  /** A token from `acme/sync`'s job, GHE's repository 501. */
  private def claims(
      repository: String = "acme/sync",
      id: Long = 501L,
      ref: String = "refs/heads/trunk",
      event: Option[String] = Some("schedule")
  ): OidcClaims =
    OidcClaims(
      repository = repository,
      subject = s"repo:$repository:ref:$ref",
      repositoryVisibility = Visibility.Internal,
      repositoryId = GheRepoId(id),
      sha = "a" * 40,
      ref = ref,
      refProtected = true,
      event = event
    )

  pureTest("a token may delegate only for its own organization, and never from a pull request") {
    expect.all(
      claims().mayDelegate("acme") == Right(()),
      claims().mayDelegate("ACME") == Right(()),
      claims().mayDelegate("other") ==
        Left(DelegationError.OtherOrganization(token = "acme/sync", upload = "other")),
      // `acme-labs` starts with `acme`, and is not it.
      claims().mayDelegate("acme-labs").isLeft,
      claims(event = Some("pull_request")).mayDelegate("acme") ==
        Left(DelegationError.PullRequest("pull_request")),
      claims(event = Some("pull_request_target")).mayDelegate("acme") ==
        Left(DelegationError.PullRequest("pull_request_target")),
      claims(event = Some("workflow_dispatch")).mayDelegate("acme") == Right(()),
      claims(event = None).mayDelegate("acme") == Right(())
    )
  }

  pureTest(
    "a sync repository delegates from its default branch, to the repository GHE says it is"
  ) {
    val designated = SyncDesignation.Designated(designatedSync)
    expect.all(
      claims().delegatedBy(designated) == Right(designatedSync),
      claims(ref = "refs/heads/main").delegatedBy(designated) ==
        Left(DelegationError.NotDefaultBranch("refs/heads/main", "trunk")),
      // A tag named like the branch is not the branch.
      claims(ref = "refs/tags/trunk").delegatedBy(designated).isLeft,
      // The name the token was minted under now belongs to another repository.
      claims(id = 502L).delegatedBy(designated) ==
        Left(DelegationError.OtherRepository("acme/sync")),
      claims().delegatedBy(SyncDesignation.NotInstalled) ==
        Left(DelegationError.NotInstalled("acme/sync")),
      claims().delegatedBy(SyncDesignation.AllRepositories) ==
        Left(DelegationError.AllRepositories("acme/sync")),
      claims().delegatedBy(SyncDesignation.NoApp) == Left(DelegationError.NoApp)
    )
  }

  pureTest("a sync repository covers only repositories GHE puts in its organization, by id") {
    def target(ownerId: Long, name: String = "acme/widgets") =
      GheRepository(GheRepoId(600L), name, Visibility.Private, false, "main", GheAccountId(ownerId))
    expect.all(
      designatedSync.covers(target(9L)) == Right(()),
      // Named as if in `acme`, owned by another organization.
      designatedSync.covers(target(10L)) ==
        Left(DelegationError.OtherOrganization(token = "acme/sync", upload = "acme/widgets"))
    )
  }
}
