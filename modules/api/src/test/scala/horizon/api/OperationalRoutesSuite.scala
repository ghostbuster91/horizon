package horizon.api

import java.time.Instant

import caliban.{GraphQLRequest, InputValue, Value}
import cats.effect.unsafe.IORuntime
import cats.effect.{IO, Resource}
import org.http4s.dsl.Http4sDsl
import org.http4s.{Header, HttpRoutes, Method, Request, Status, Uri}
import org.typelevel.ci.*
import weaver.SimpleIOSuite
import zio.interop.catz.*
import zio.{Runtime, Task, Unsafe, ZEnvironment}

import horizon.api.http.{CorsPolicy, DeviceLoginRoutes, HealthRoutes, HomeRoutes, LoginRoutes}
import horizon.auth.{AuthenticatedSession, UserId}

/** Tests for operational HTTP routes and guards: `/healthz`, `/readyz`, per-user ad-hoc
  * GraphQL rate limiting, CORS policy, and configurable cookie security.
  */
object OperationalRoutesSuite extends SimpleIOSuite {

  private given IORuntime = IORuntime.global

  private val harness = ApiHarness.create("api_operational")

  private val user1 = ViewerContext(
    RequestIdentity.Human(
      AuthenticatedSession(UserId(101L), "alice", "tok-1", Nil, Instant.MAX)
    ),
    RepoAccess.signedIn(Set.empty)
  )
  private val user2 = ViewerContext(
    RequestIdentity.Human(
      AuthenticatedSession(UserId(202L), "bob", "tok-2", Nil, Instant.MAX)
    ),
    RepoAccess.signedIn(Set.empty)
  )

  private def runZio[A](task: Task[A]): IO[A] =
    IO.fromFuture(IO(Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))))

  test("HealthRoutes serves 200 on /healthz and /readyz when Postgres is reachable, 503 when not") {
    harness.withResources { resources =>
      val healthyRoutes = HealthRoutes.routes(resources).orNotFound
      val brokenPool    = Resource.eval(IO.raiseError(RuntimeException("postgres unreachable")))
      val brokenRoutes  = HealthRoutes.routes(resources.copy(pool = brokenPool)).orNotFound

      for {
        healthResp <-
          runZio(
            healthyRoutes.run(Request[Task](Method.GET, Uri.unsafeFromString("/healthz")))
          )
        readyResp <- runZio(
                       healthyRoutes.run(Request[Task](Method.GET, Uri.unsafeFromString("/readyz")))
                     )
        readyBody <- runZio(readyResp.bodyText.compile.string)
        downResp  <- runZio(
                      brokenRoutes.run(Request[Task](Method.GET, Uri.unsafeFromString("/readyz")))
                    )
        downBody <- runZio(downResp.bodyText.compile.string)
      } yield expect.all(
        healthResp.status == Status.Ok,
        readyResp.status == Status.Ok,
        readyBody.contains("ready"),
        downResp.status == Status.ServiceUnavailable,
        downBody.contains("postgres unreachable")
      )
    }
  }

  test("HomeRoutes serves the landing page on / without a session, as text/html behind a CSP") {
    // Mounted the way Main mounts it, so the Router's prefix handling of "/" is covered too.
    val routes = org.http4s.server.Router("/" -> HomeRoutes.routes).orNotFound
    for {
      resp <- runZio(routes.run(Request[Task](Method.GET, Uri.unsafeFromString("/"))))
      body <- runZio(resp.bodyText.compile.string)
      miss <- runZio(routes.run(Request[Task](Method.GET, Uri.unsafeFromString("/nope"))))
    } yield expect.all(
      resp.status == Status.Ok,
      resp.contentType.exists(_.mediaType.isText),
      resp.headers.get(ci"Content-Security-Policy").isDefined,
      body.contains("href=\"/login\""),
      miss.status == Status.NotFound
    )
  }

  test("AdHocRateLimiter isolates per-user buckets and throttles once burst is exhausted") {
    for {
      limiter <- AdHocRateLimiter.instance(permitsPerMinute = 60, burst = 2)
      a1      <- limiter.allow(UserId(1L))
      a2      <- limiter.allow(UserId(1L))
      a3      <- limiter.allow(UserId(1L))
      b1      <- limiter.allow(UserId(2L))
    } yield expect.all(a1, a2, !a3, b1)
  }

  test(
    "GraphQLApi rate-limits ad-hoc human queries without blocking pre-registered persisted queries"
  ) {
    val persistedHash = "viewer-persisted-hash"
    val persistedMap  = Map(persistedHash -> "{ viewer { login } }")
    val adHocReq      = GraphQLRequest(query = Some("{ viewer { login } }"))
    val persistedReq  = GraphQLRequest(
      query = None,
      extensions = Some(
        Map(
          "persistedQuery" -> InputValue.ObjectValue(
            Map(
              "version"    -> Value.IntValue(1),
              "sha256Hash" -> Value.StringValue(persistedHash)
            )
          )
        )
      )
    )

    harness.withEnv { env =>
      for {
        limiter <- AdHocRateLimiter.instance(permitsPerMinute = 60, burst = 1)
        results <-
          runZio {
            GraphQLApi.build(env, persistedMap, limiter).flatMap { api =>
              zio.ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
                for {
                  firstAdHoc <-
                    interpreter.provideEnvironment(ZEnvironment(user1)).executeRequest(adHocReq)
                  secondAdHoc <-
                    interpreter.provideEnvironment(ZEnvironment(user1)).executeRequest(adHocReq)
                  otherUserAdHoc <-
                    interpreter.provideEnvironment(ZEnvironment(user2)).executeRequest(adHocReq)
                  persistedAfter <-
                    interpreter.provideEnvironment(ZEnvironment(user1)).executeRequest(persistedReq)
                } yield (firstAdHoc, secondAdHoc, otherUserAdHoc, persistedAfter)
              }
            }
          }
      } yield {
        val (firstAdHoc, secondAdHoc, otherUserAdHoc, persistedAfter) = results
        expect.all(
          firstAdHoc.errors.isEmpty,
          secondAdHoc.errors.exists(_.msg.contains("rate limit")),
          otherUserAdHoc.errors.isEmpty,
          persistedAfter.errors.isEmpty
        )
      }
    }
  }

  test("CorsPolicy parses strict origins and attaches CORS headers only for allowed origins") {
    val dsl = Http4sDsl[Task]
    import dsl.*
    val baseApp = HttpRoutes.of[Task] { case GET -> Root / "ping" => Ok("pong") }.orNotFound

    val parsedOk  = CorsPolicy.parseOriginHost("https://ghe.example.com")
    val parsedBad = CorsPolicy.parseOriginHost("https://ghe.example.com/with-path")
    val allowed   = parsedOk.toOption.toSet
    val wrapped   = CorsPolicy.wrap(baseApp, allowed)
    val noCors    = CorsPolicy.wrap(baseApp, Set.empty)

    val allowedOriginHeader = Header.Raw(ci"Origin", "https://ghe.example.com")
    val otherOriginHeader   = Header.Raw(ci"Origin", "https://evil.example.com")

    for {
      okResp <- runZio(
                  wrapped.run(
                    Request[Task](Method.GET, Uri.unsafeFromString("/ping"))
                      .putHeaders(allowedOriginHeader)
                  )
                )
      deniedResp <- runZio(
                      wrapped.run(
                        Request[Task](Method.GET, Uri.unsafeFromString("/ping"))
                          .putHeaders(otherOriginHeader)
                      )
                    )
      disabledResp <- runZio(
                        noCors.run(
                          Request[Task](Method.GET, Uri.unsafeFromString("/ping"))
                            .putHeaders(allowedOriginHeader)
                        )
                      )
    } yield expect.all(
      parsedOk.isRight,
      parsedBad.isLeft,
      okResp.headers.get(ci"Access-Control-Allow-Origin").isDefined,
      okResp.headers.get(ci"Access-Control-Allow-Credentials").isDefined,
      deniedResp.headers.get(ci"Access-Control-Allow-Origin").isEmpty,
      disabledResp.headers.get(ci"Access-Control-Allow-Origin").isEmpty
    )
  }

  test("LoginRoutes honors secureCookies=false for local HTTP development") {
    harness.withResources { resources =>
      val insecureRoutes = LoginRoutes.routes(resources, secureCookies = false).orNotFound
      runZio(
        insecureRoutes.run(Request[Task](Method.GET, Uri.unsafeFromString("/login")))
      ).map { resp =>
        val cookie = resp.cookies.find(_.name == LoginRoutes.OAuthStateCookieName)
        expect.all(
          resp.status == Status.TemporaryRedirect,
          cookie.exists(c => c.httpOnly && !c.secure)
        )
      }
    }
  }

  test("a browser login's session cookie lasts as long as the session: a day") {
    import horizon.api.http.ViewerLayer
    import horizon.auth.{GheOAuth, GheOAuthError, GheTokenResponse, GheViewer, UserSessions}

    val ghe = new GheOAuth[IO] {
      def authorizeUrl(state: String, challenge: String): Uri =
        Uri.unsafeFromString("https://ghe.example.com/authorize").withQueryParam("state", state)
      def exchangeCode(
          code: String,
          verifier: String
      ): IO[Either[GheOAuthError, GheTokenResponse]] =
        IO.pure(Right(GheTokenResponse("ghu_cookie", "bearer", "repo")))
      def fetchViewer(accessToken: String): IO[GheViewer] =
        IO.pure(GheViewer(9101L, "cookie-user"))
    }

    harness.withResources { resources =>
      val routes = LoginRoutes.routes(resources.copy(gheOAuth = ghe)).orNotFound
      for {
        login <- runZio(routes.run(Request[Task](Method.GET, Uri.unsafeFromString("/login"))))
        state  = login.cookies
                  .find(_.name == LoginRoutes.OAuthStateCookieName)
                  .map(_.content)
                  .getOrElse("")
        callback <- runZio(
                      routes.run(
                        Request[Task](
                          Method.GET,
                          Uri
                            .unsafeFromString("/callback")
                            .withQueryParam("state", state)
                            .withQueryParam("code", "the-code")
                        ).addCookie(LoginRoutes.OAuthStateCookieName, state)
                      )
                    )
        session = callback.cookies.find(_.name == ViewerLayer.SessionCookieName)
      } yield expect.all(
        callback.status == Status.TemporaryRedirect,
        session.flatMap(_.maxAge) == Some(UserSessions.Lifetime.toSeconds),
        UserSessions.Lifetime.toSeconds == 86400L
      )
    }
  }

  test("an hzs_ bearer is the human whose session it is; logging out with it revokes it") {
    import scala.concurrent.duration.*
    import horizon.auth.{AppUsers, UserSessions}
    import horizon.api.http.ViewerLayer
    import org.http4s.headers.Authorization
    import org.http4s.{AuthScheme, Credentials}

    def viewerFor(resources: AppResources, bearer: String): IO[RequestIdentity] =
      runZio(
        zio.ZIO.scoped(
          ViewerLayer
            .fromRequest(
              Request[Task](Method.POST, Uri.unsafeFromString("/api/graphql"))
                .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, bearer))),
              resources
            )
            .build
            .map(_.get[ViewerContext].identity)
        )
      )

    harness.withResources { resources =>
      for {
        token <-
          resources.pool.use { session =>
            AppUsers.sql(session).upsert(9001L, "editor-user").flatMap { userId =>
              UserSessions.sql(session, resources.sessionCipher).create(userId, "ghu_e", Nil, 1.day)
            }
          }
        before <- viewerFor(resources, token.bearerValue)
        ci     <- viewerFor(resources, "an-upload-token")
        logout <- runZio(
                    LoginRoutes
                      .routes(resources)
                      .orNotFound
                      .run(
                        Request[Task](Method.POST, Uri.unsafeFromString("/logout"))
                          .putHeaders(
                            Authorization(Credentials.Token(AuthScheme.Bearer, token.bearerValue))
                          )
                      )
                  )
        after <- viewerFor(resources, token.bearerValue)
      } yield expect.all(
        before match {
          case RequestIdentity.Human(session) => session.gheLogin == "editor-user"
          case _                              => false
        },
        ci == RequestIdentity.Bearer("an-upload-token"),
        logout.status == Status.NoContent,
        after == RequestIdentity.Anonymous
      )
    }
  }

  test("GraphQLApi rate-limits CI bearer tokens and rejects multi-root aliased CI queries") {
    val bearer1 = ViewerContext(RequestIdentity.Bearer("tok-a"), RepoAccess.publicOnly)
    val bearer2 = ViewerContext(RequestIdentity.Bearer("tok-b"), RepoAccess.publicOnly)
    val single  = GraphQLRequest(query = Some("""{ ingestJob(id: "1") { id } }"""))
    val aliased = GraphQLRequest(
      query = Some("""{ a: ingestJob(id: "1") { id } b: ingestJob(id: "2") { id } }""")
    )

    harness.withEnv { env =>
      for {
        bearerLimiter <-
          RateLimiter.instance[scodec.bits.ByteVector](permitsPerMinute = 60, burst = 1)
        results <-
          runZio {
            GraphQLApi
              .build(env, bearerRateLimiter = bearerLimiter)
              .flatMap(api => zio.ZIO.fromEither(api.interpreterEither))
              .flatMap { interpreter =>
                for {
                  first <-
                    interpreter.provideEnvironment(ZEnvironment(bearer1)).executeRequest(single)
                  second <-
                    interpreter.provideEnvironment(ZEnvironment(bearer1)).executeRequest(single)
                  other <-
                    interpreter.provideEnvironment(ZEnvironment(bearer2)).executeRequest(aliased)
                } yield (first, second, other)
              }
          }
      } yield {
        val (first, second, other) = results
        expect.all(
          first.errors.isEmpty,
          second.errors.exists(_.msg.contains("rate limit")),
          other.errors.exists(_.msg.contains("one ingest control-plane field"))
        )
      }
    }
  }

  test("DeviceLoginRoutes rate-limits /start and /poll and returns 400 on malformed JSON") {
    import scala.concurrent.duration.*
    import horizon.auth.{GheDeviceAuth, GheDeviceCode, GheDevicePoll, GheOAuthError}

    val stubDevice = new GheDeviceAuth[IO] {
      def requestDeviceCode: IO[Either[GheOAuthError, GheDeviceCode]] =
        IO.pure(
          Right(
            GheDeviceCode(
              deviceCode = "dev-code",
              userCode = "ABCD-1234",
              verificationUri = "https://ghe.example.com/login/device",
              expiresIn = 15.minutes,
              interval = 5.seconds
            )
          )
        )
      def poll(deviceCode: String): IO[GheDevicePoll] = IO.pure(GheDevicePoll.Pending)
    }

    harness.withResources { resources =>
      for {
        startPerClient <- RateLimiter.instance[String](permitsPerMinute = 60, burst = 1)
        startGlobal    <- RateLimiter.instance[Unit](permitsPerMinute = 60, burst = 10)
        pollPerClient  <- RateLimiter.instance[String](permitsPerMinute = 60, burst = 2)
        limiters        = DeviceLoginRoutes.RateLimiters(startPerClient, startGlobal, pollPerClient)
        app             =
          DeviceLoginRoutes.routes(resources.copy(gheDeviceAuth = stubDevice), limiters).orNotFound
        start1 <-
          runZio(app.run(Request[Task](Method.POST, Uri.unsafeFromString("/auth/device/start"))))
        start2 <-
          runZio(app.run(Request[Task](Method.POST, Uri.unsafeFromString("/auth/device/start"))))
        badPoll <- runZio(
                     app.run(
                       Request[Task](Method.POST, Uri.unsafeFromString("/auth/device/poll"))
                         .withEntity("not-json")
                     )
                   )
        okPoll <- runZio(
                    app.run(
                      Request[Task](Method.POST, Uri.unsafeFromString("/auth/device/poll"))
                        .withEntity("""{"handle":"bad"}""")
                    )
                  )
        throttledPoll <- runZio(
                           app.run(
                             Request[Task](Method.POST, Uri.unsafeFromString("/auth/device/poll"))
                               .withEntity("""{"handle":"bad"}""")
                           )
                         )
      } yield expect.all(
        start1.status == Status.Ok,
        start2.status == Status.TooManyRequests,
        badPoll.status == Status.BadRequest,
        okPoll.status == Status.Ok,
        throttledPoll.status == Status.TooManyRequests
      )
    }
  }
}
