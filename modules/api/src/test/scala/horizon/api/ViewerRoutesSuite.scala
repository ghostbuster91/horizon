package horizon.api

import java.time.Instant

import cats.effect.IO
import org.http4s.server.Router
import org.http4s.{Method, Request, Status, Uri}
import weaver.SimpleIOSuite
import zio.interop.catz.*
import zio.{Task, ZIO}

import horizon.api.CrossRepoIngest.runZio
import horizon.api.http.{LoginRoutes, ViewerRoutes}
import horizon.auth.{AuthenticatedSession, UserId}

/** ADR 0047: `/view/…` is Horizon's viewer, one page for every file, shown to anyone signed
  * in, and its script and stylesheet are the ones the build linked into the jar. What the
  * page may read is the GraphQL API's to say, field by field.
  */
object ViewerRoutesSuite extends SimpleIOSuite {

  private val someone: ViewerContext =
    ViewerContext(
      RequestIdentity.Human(AuthenticatedSession(UserId(1L), "octocat", "token", Nil, Instant.MAX)),
      RepoAccess.signedIn(Set.empty)
    )

  private val anonymous = ViewerContext(RequestIdentity.Anonymous, RepoAccess.publicOnly)

  private val file = s"/view/acme/app/${"a" * 40}/src/main/App.java"

  /** Mounted the way `Main` mounts it, with `viewer` as whoever sent every request. */
  private def get(viewer: ViewerContext, path: String): IO[(Status, Map[String, String], String)] =
    runZio(
      ViewerRoutes.Assets.load.flatMap { assets =>
        val routes = Router(
          "/" -> ViewerRoutes.routes(assets, (_: Request[Task]) => ZIO.succeed(viewer))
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

  test("anyone signed in gets the one page for every file, behind a CSP of its own files") {
    for {
      (status, headers, body) <- get(someone, file)
      (deeper, _, _)          <- get(someone, "/view/maven:com.acme/lib/abc/a/b/c/D.java")
    } yield {
      val policy = headers.getOrElse("content-security-policy", "")
      expect.all(
        status == Status.Ok,
        deeper == Status.Ok,
        headers.get("content-type").exists(_.startsWith("text/html")),
        policy.contains("script-src 'self'"),
        policy.contains("frame-ancestors 'none'"),
        body.contains("/viewer/viewer.js"),
        body.contains("/viewer/viewer.css")
      )
    }
  }

  test("anyone not signed in is sent to sign in, and back to the file after") {
    for {
      (status, headers, _) <- get(anonymous, file)
    } yield {
      val location = headers.getOrElse("location", "")
      val next     = Uri.unsafeFromString(location).query.params.get("next")
      expect.all(
        status == Status.TemporaryRedirect,
        location.startsWith("/login?"),
        next == Some(file)
      )
    }
  }

  test("the linked script and the stylesheet are served to anyone, typed, and never sniffed") {
    for {
      (scriptStatus, scriptHeaders, script) <- get(anonymous, "/viewer/viewer.js")
      (styleStatus, styleHeaders, style)    <- get(anonymous, "/viewer/viewer.css")
      (missing, _, _)                       <- get(someone, "/viewer/other.js")
    } yield expect.all(
      scriptStatus == Status.Ok,
      scriptHeaders.get("content-type").exists(_.startsWith("text/javascript")),
      scriptHeaders.get("x-content-type-options") == Some("nosniff"),
      // The viewer's own code, linked: the persisted query it sends is named in it.
      script.contains("WebFile"),
      styleStatus == Status.Ok,
      styleHeaders.get("content-type").exists(_.startsWith("text/css")),
      style.contains(".tok"),
      missing == Status.NotFound
    )
  }

  pureTest("a login comes back only to the admin panel or a file in the viewer") {
    expect.all(
      LoginRoutes.safeNext("/admin") == Some("/admin"),
      LoginRoutes.safeNext(file) == Some(file),
      LoginRoutes.safeNext("https://evil.example.com/view/x") == None,
      LoginRoutes.safeNext("//evil.example.com/view/x") == None,
      LoginRoutes.safeNext("/view/\\evil") == None,
      LoginRoutes.safeNext("/graphiql") == None,
      LoginRoutes.safeNext("/admin/../graphiql") == None,
      LoginRoutes.loginFor("/elsewhere").renderString == "/login"
    )
  }
}
