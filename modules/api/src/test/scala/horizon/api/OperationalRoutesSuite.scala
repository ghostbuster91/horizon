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

import horizon.api.http.{CorsPolicy, HealthRoutes, LoginRoutes}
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
}
