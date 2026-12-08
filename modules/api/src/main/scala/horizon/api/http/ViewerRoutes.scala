package horizon.api.http

import org.http4s.dsl.Http4sDsl
import org.http4s.headers.{Location, `Content-Type`}
import org.http4s.{Charset, HttpRoutes, MediaType, Request, Response}
import zio.Task
import zio.interop.catz.*

import horizon.api.{AppResources, RequestIdentity, ViewerContext}

/** `/view/<owner>/<name>/<commit>/<path>` — Horizon's own viewer (ADR 0047): a file as
  * Horizon has it, for every location no code host has a page for (a generated source, a
  * Maven artifact's file) and any other someone opens. One page for every path, its script
  * and its stylesheet, read from the api's own jar, where the build puts the `codeViewer`
  * module's link.
  *
  * The page is shown to anyone signed in; anyone else is sent to `/login`, and back here
  * after. That guards nothing: the page holds no data, the script reads the file from the
  * address and asks the GraphQL API for it, and every field there filters by the viewer's
  * access (ADR 0013). The script and stylesheet are the same for everyone.
  */
object ViewerRoutes {

  type Assets = PageAssets

  object Assets {
    val load: Task[Assets] =
      PageAssets.load("horizon/viewer/", "viewer.js", "viewer.css", "the viewer")
  }

  private val dsl = Http4sDsl[Task]
  import dsl.*

  import PageAssets.{Html, NoSniff, Revalidate, SecurityPolicy}

  def routes(assets: Assets, resources: AppResources): HttpRoutes[Task] =
    routes(assets, ViewerLayer.resolve(_, resources))

  private[api] def routes(
      assets: Assets,
      viewer: Request[Task] => Task[ViewerContext]
  ): HttpRoutes[Task] =
    HttpRoutes.of[Task] {
      case GET -> Root / "viewer" / "viewer.js" =>
        file(assets.script, MediaType.text.javascript)
      case GET -> Root / "viewer" / "viewer.css" =>
        file(assets.stylesheet, MediaType.text.css)
      case request @ GET -> "view" /: _ =>
        viewer(request).flatMap(context => page(assets, request, context))
    }

  private def page(
      assets: Assets,
      request: Request[Task],
      context: ViewerContext
  ): Task[Response[Task]] =
    context.identity match {
      case RequestIdentity.Human(_) =>
        Ok(assets.page, Html, SecurityPolicy, NoSniff, Revalidate)
      case _ =>
        TemporaryRedirect(Location(LoginRoutes.loginFor(request.uri.path.renderString)))
    }

  private def file(body: String, mediaType: MediaType): Task[Response[Task]] =
    Ok(body, `Content-Type`(mediaType, Charset.`UTF-8`), NoSniff, Revalidate)
}
