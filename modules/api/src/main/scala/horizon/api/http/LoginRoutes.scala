package horizon.api.http

import org.http4s.*
import org.http4s.dsl.Http4sDsl
import org.http4s.headers.Location
import zio.Task
import zio.interop.catz.*

import horizon.api.{AppResources, Bridge}
import horizon.auth.{LoginError, LoginFlow}

/** Spec §5's human login, as HTTP: everything `LoginFlow` itself says is "that layer's
  * problem" — the redirect, the callback, the cookie. Not GraphQL, because there is
  * nothing to batch or paginate here and a redirect is not a query.
  */
object LoginRoutes {

  private val dsl = Http4sDsl[Task]
  import dsl.*

  def routes(resources: AppResources): HttpRoutes[Task] =
    HttpRoutes.of[Task] {
      case GET -> Root / "login" =>
        Bridge
          .task(resources.pool.use(session => loginFlow(resources, session).start))(using
            resources.ioRuntime
          )
          .flatMap(uri => TemporaryRedirect(Location(uri)))

      case GET -> Root / "callback" :? StateParam(state) +& CodeParam(code) =>
        Bridge
          .task(
            resources.pool.use(session => loginFlow(resources, session).complete(state, code))
          )(using resources.ioRuntime)
          .flatMap {
            case Left(error)    => Forbidden(describe(error))
            case Right(session) =>
              TemporaryRedirect(Location(Uri.unsafeFromString("/"))).map(
                _.addCookie(
                  ResponseCookie(
                    ViewerLayer.SessionCookieName,
                    session.cookieValue,
                    httpOnly = true,
                    secure = true,
                    sameSite = Some(SameSite.Lax),
                    path = Some("/")
                  )
                )
              )
          }
    }

  private def loginFlow(
      resources: AppResources,
      session: skunk.Session[cats.effect.IO]
  ): LoginFlow =
    LoginFlow.instance(resources.gheOAuth, session, resources.sessionCipher)

  private def describe(error: LoginError): String = error match {
    case LoginError.UnknownOrExpiredState => "login attempt expired or was not recognized"
    case LoginError.Rejected(err, desc)   =>
      s"GHE rejected the login: $err${desc.fold("")(d => s" ($d)")}"
    case LoginError.ProviderError(detail) => s"GHE login failed: $detail"
  }

  private object StateParam extends QueryParamDecoderMatcher[String]("state")
  private object CodeParam  extends QueryParamDecoderMatcher[String]("code")
}
