package horizon.api.http

import org.http4s.dsl.Http4sDsl
import org.http4s.headers.{Location, `Content-Type`}
import org.http4s.{Charset, HttpRoutes, MediaType, Request, Response}
import zio.Task
import zio.interop.catz.*

import horizon.api.{AppResources, RequestIdentity, ViewerContext}

/** `/admin` — the admin panel (ADR 0041): one page, its script and its stylesheet, all
  * read from the api's own jar, where the build puts the `adminPanel` module's link.
  *
  * The page is shown only to an admin (`HORIZON_ADMIN_LOGINS`): anyone not signed in is
  * sent to `/login`, anyone else is told no. That is for the person's sake and guards
  * nothing: the page holds no data, and every query it sends is refused by its resolver to
  * anyone but an admin (ADR 0037). The script and stylesheet are the same for everyone, so
  * they are served without asking who wants them. The script asks the api for its
  * queries' hashes (`PersistedQueryRoutes`, ADR 0042).
  */
object AdminRoutes {

  /** The three files, read once at startup. */
  type Assets = PageAssets

  object Assets {
    val load: Task[Assets] =
      PageAssets.load("horizon/admin/", "admin.js", "admin.css", "the admin panel")
  }

  private val dsl = Http4sDsl[Task]
  import dsl.*

  import PageAssets.{NoSniff, Revalidate, SecurityPolicy as PageSecurityPolicy}

  private val NotAdminPage: String =
    """<!doctype html>
      |<html lang="en">
      |<head><meta charset="utf-8"><title>Horizon admin</title></head>
      |<body>
      |<h1>Not an admin</h1>
      |<p>The admin panel is for the GHE logins that <code>HORIZON_ADMIN_LOGINS</code> names.
      |<a href="/">Back to Horizon</a>.</p>
      |</body>
      |</html>
      |""".stripMargin

  def routes(assets: Assets, resources: AppResources): HttpRoutes[Task] =
    routes(assets, resources.admins, ViewerLayer.resolve(_, resources))

  /** `viewer` is who sent a request, as the GraphQL route resolves it ([[ViewerLayer]]);
    * `admins` the lower-cased logins of `HORIZON_ADMIN_LOGINS`.
    */
  private[api] def routes(
      assets: Assets,
      admins: Set[String],
      viewer: Request[Task] => Task[ViewerContext]
  ): HttpRoutes[Task] =
    HttpRoutes.of[Task] {
      case request @ GET -> Root / "admin" =>
        viewer(request).flatMap(context => page(assets, admins, context))
      case GET -> Root / "admin" / "admin.js" =>
        file(assets.script, MediaType.text.javascript)
      case GET -> Root / "admin" / "admin.css" =>
        file(assets.stylesheet, MediaType.text.css)
    }

  private def page(
      assets: Assets,
      admins: Set[String],
      context: ViewerContext
  ): Task[Response[Task]] =
    context.identity match {
      case RequestIdentity.Human(session) if admins.contains(session.gheLogin.toLowerCase) =>
        Ok(assets.page, html, PageSecurityPolicy, NoSniff, Revalidate)
      case RequestIdentity.Human(_) =>
        Forbidden(NotAdminPage, html, PageSecurityPolicy, NoSniff)
      case _ =>
        TemporaryRedirect(Location(LoginRoutes.loginFor("/admin")))
    }

  private def file(body: String, mediaType: MediaType): Task[Response[Task]] =
    Ok(body, `Content-Type`(mediaType, Charset.`UTF-8`), NoSniff, Revalidate)

  private val html: `Content-Type` = PageAssets.Html
}
