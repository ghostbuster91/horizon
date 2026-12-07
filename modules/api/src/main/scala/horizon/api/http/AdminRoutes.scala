package horizon.api.http

import java.nio.charset.StandardCharsets.UTF_8

import io.circe.Json
import org.http4s.dsl.Http4sDsl
import org.http4s.headers.{Location, `Cache-Control`, `Content-Type`}
import org.http4s.{CacheDirective, Charset, Header, HttpRoutes, MediaType, Request, Response, Uri}
import org.typelevel.ci.*
import zio.interop.catz.*
import zio.{Task, ZIO}

import horizon.api.{AppResources, RequestIdentity, ViewerContext}
import horizon.queries.AdminQueries

/** `/admin` — the admin panel (ADR 0041): one page, its script and its stylesheet, all
  * read from the api's own jar, where the build puts the `adminPanel` module's link.
  *
  * The page is shown only to an admin (`HORIZON_ADMIN_LOGINS`): anyone not signed in is
  * sent to `/login`, anyone else is told no. That is for the person's sake and guards
  * nothing: the page holds no data, and every query it sends is refused by its resolver to
  * anyone but an admin (ADR 0037). The script and stylesheet are the same for everyone, so
  * they are served without asking who wants them.
  *
  * The page carries the hash of each query the panel sends, by name, in a JSON data block
  * (`#horizon-queries`). The hashes are the very ones the api registered its persisted
  * queries by, so the browser never hashes anything, and the page works without the
  * secure context WebCrypto would need.
  */
object AdminRoutes {

  /** The three files, read once at startup; `page` with the queries' hashes in it. */
  final case class Assets private (page: String, script: String, stylesheet: String)

  object Assets {

    private val Prefix = "horizon/admin/"

    /** Fails when the build did not put them in the jar, rather than serving 404s later. */
    val load: Task[Assets] =
      for {
        template   <- read("index.html")
        page       <- withQueries(template)
        script     <- read("admin.js")
        stylesheet <- read("admin.css")
      } yield Assets(page, script, stylesheet)

    private val Placeholder = "@QUERIES@"

    /** `{"AdminApproveArtifact": "<sha-256>", …}`, in the data block the page reads. A `<`
      * could close the block early, so none is left in it; names and hex hashes have
      * none anyway.
      */
    private def withQueries(template: String): Task[String] =
      if !template.contains(Placeholder) then
        ZIO.fail(IllegalStateException(s"the admin panel's index.html has no $Placeholder"))
      else
        ZIO.succeed(
          template.replace(
            Placeholder,
            Json
              .obj(
                AdminQueries.all.map(query => query.operationName -> Json.fromString(query.hash))*
              )
              .noSpaces
              .replace("<", "\\u003c")
          )
        )

    private def read(name: String): Task[String] =
      ZIO
        .attemptBlocking(Option(getClass.getClassLoader.getResourceAsStream(Prefix + name)))
        .flatMap {
          case None =>
            ZIO.fail(
              IllegalStateException(
                s"the admin panel's $name is not on the classpath ($Prefix$name)"
              )
            )
          case Some(stream) =>
            ZIO
              .attemptBlocking(new String(stream.readAllBytes(), UTF_8))
              .ensuring(
                ZIO.succeed(stream.close())
              )
        }
  }

  private val dsl = Http4sDsl[Task]
  import dsl.*

  /** Only what the page loads from its own origin, and requests to the API there. */
  private val PageSecurityPolicy: Header.Raw =
    Header.Raw(
      ci"Content-Security-Policy",
      "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; " +
        "frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
    )

  private val NoSniff: Header.Raw = Header.Raw(ci"X-Content-Type-Options", "nosniff")

  /** A new deploy's script must reach an open browser on its next load. */
  private val Revalidate: `Cache-Control` = `Cache-Control`(CacheDirective.`no-cache`())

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
        TemporaryRedirect(Location(Uri.unsafeFromString("/login")))
    }

  private def file(body: String, mediaType: MediaType): Task[Response[Task]] =
    Ok(body, `Content-Type`(mediaType, Charset.`UTF-8`), NoSniff, Revalidate)

  private val html: `Content-Type` = `Content-Type`(MediaType.text.html, Charset.`UTF-8`)
}
