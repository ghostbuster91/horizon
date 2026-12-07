package horizon.api

import java.time.Instant

import cats.effect.IO
import org.http4s.server.Router
import org.http4s.{Method, Request, Status, Uri}
import weaver.SimpleIOSuite
import zio.interop.catz.*
import zio.{Task, ZIO}

import horizon.api.CrossRepoIngest.runZio
import horizon.api.http.AdminRoutes
import horizon.auth.{AuthenticatedSession, UserId}

/** ADR 0041: `/admin` is shown to an admin only, and its script and stylesheet are the
  * ones the build linked into the jar. Who may change anything is `ArtifactApiSuite`'s.
  */
object AdminRoutesSuite extends SimpleIOSuite {

  private def human(login: String): ViewerContext =
    ViewerContext(
      RequestIdentity.Human(AuthenticatedSession(UserId(1L), login, "token", Nil, Instant.MAX)),
      RepoAccess.signedIn(Set.empty)
    )

  private val anonymous = ViewerContext(RequestIdentity.Anonymous, RepoAccess.publicOnly)

  /** Mounted the way `Main` mounts it, with `viewer` as whoever sent every request. */
  private def get(viewer: ViewerContext, path: String): IO[(Status, Map[String, String], String)] =
    runZio(
      AdminRoutes.Assets.load.flatMap { assets =>
        val routes = Router(
          "/" -> AdminRoutes.routes(
            assets,
            Set("octocat"),
            (_: Request[Task]) => ZIO.succeed(viewer)
          )
        ).orNotFound
        routes.run(Request[Task](Method.GET, Uri.unsafeFromString(path))).flatMap { response =>
          response.bodyText.compile.string.map { body =>
            val headers =
              response.headers.headers.map(h => h.name.toString.toLowerCase -> h.value).toMap
            (response.status, headers, body)
          }
        }
      }
    )

  test("an admin gets the page, behind a CSP that lets it load only its own files") {
    for {
      (status, headers, body) <- get(human("Octocat"), "/admin")
    } yield {
      val policy = headers.getOrElse("content-security-policy", "")
      expect.all(
        status == Status.Ok,
        headers.get("content-type").exists(_.startsWith("text/html")),
        policy.contains("script-src 'self'"),
        policy.contains("connect-src 'self'"),
        policy.contains("frame-ancestors 'none'"),
        body.contains("/admin/admin.js"),
        body.contains("/admin/admin.css"),
        !body.contains("@QUERIES@")
      ) and expect(hashes(body) == Some(expected))
    }
  }

  /** What the page says each query's hash is: the api's own, which it registered them by. */
  private val expected: Map[String, String] =
    horizon.queries.AdminQueries.all.map(query => query.operationName -> query.hash).toMap

  private def hashes(page: String): Option[Map[String, String]] =
    "(?s)<script id=\"horizon-queries\" type=\"application/json\">(.*?)</script>".r
      .findFirstMatchIn(page)
      .flatMap(found => io.circe.parser.decode[Map[String, String]](found.group(1)).toOption)

  test("anyone not signed in is sent to sign in, and anyone else signed in is refused") {
    for {
      (anonymousStatus, anonymousHeaders, _) <- get(anonymous, "/admin")
      (strangerStatus, _, strangerBody)      <- get(human("mallory"), "/admin")
    } yield expect.all(
      anonymousStatus == Status.TemporaryRedirect,
      anonymousHeaders.get("location") == Some("/login"),
      strangerStatus == Status.Forbidden,
      strangerBody.contains("HORIZON_ADMIN_LOGINS"),
      !strangerBody.contains("admin.js")
    )
  }

  test("the linked script and the stylesheet are served to anyone, typed, and never sniffed") {
    for {
      (scriptStatus, scriptHeaders, script) <- get(anonymous, "/admin/admin.js")
      (styleStatus, styleHeaders, style)    <- get(anonymous, "/admin/admin.css")
      (missing, _, _)                       <- get(human("Octocat"), "/admin/other.js")
    } yield expect.all(
      scriptStatus == Status.Ok,
      scriptHeaders.get("content-type").exists(_.startsWith("text/javascript")),
      scriptHeaders.get("x-content-type-options") == Some("nosniff"),
      // The panel's own code, linked: the persisted query it sends is named in it.
      script.contains("AdminUnindexedArtifacts"),
      styleStatus == Status.Ok,
      styleHeaders.get("content-type").exists(_.startsWith("text/css")),
      style.contains(".version"),
      missing == Status.NotFound
    )
  }
}
