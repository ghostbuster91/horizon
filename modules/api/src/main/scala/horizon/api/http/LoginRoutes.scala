package horizon.api.http

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

import org.http4s.*
import org.http4s.dsl.Http4sDsl
import org.http4s.headers.{Authorization, Location}
import zio.Task
import zio.interop.catz.*

import horizon.api.{AppResources, Bridge}
import horizon.auth.{LoginError, LoginFlow, SessionToken, UserSessions}

/** Spec §5's human login and logout, as HTTP: everything `LoginFlow` itself says is "that
  * layer's problem" — the redirect, the CSRF state cookie, the callback, the session
  * cookie, and logout revocation.
  */
object LoginRoutes {

  val OAuthStateCookieName: String = "horizon_oauth_state"

  private val OAuthStateMaxAgeSeconds: Long = 600L
  private val SessionMaxAgeSeconds: Long    = 7L * 24L * 60L * 60L

  private val dsl = Http4sDsl[Task]
  import dsl.*

  def routes(resources: AppResources, secureCookies: Boolean = true): HttpRoutes[Task] =
    HttpRoutes.of[Task] {
      case GET -> Root / "login" =>
        Bridge
          .task(resources.pool.use(session => loginFlow(resources, session).start))(using
            resources.ioRuntime
          )
          .flatMap { uri =>
            val stateCookie = uri.params.get("state").map { state =>
              ResponseCookie(
                OAuthStateCookieName,
                state,
                maxAge = Some(OAuthStateMaxAgeSeconds),
                httpOnly = true,
                secure = secureCookies,
                sameSite = Some(SameSite.Lax),
                path = Some("/callback")
              )
            }
            TemporaryRedirect(Location(uri))
              .map(response => stateCookie.fold(response)(response.addCookie))
          }

      case req @ GET -> Root / "callback" :? StateParam(state) +& CodeParam(code) =>
        val cookieState = req.cookies.find(_.name == OAuthStateCookieName).map(_.content)
        val matches     = cookieState.exists(expected =>
          MessageDigest.isEqual(expected.getBytes(UTF_8), state.getBytes(UTF_8))
        )
        if !matches then Forbidden("OAuth state mismatch").map(clearStateCookie(_, secureCookies))
        else
          Bridge
            .task(
              resources.pool.use(session => loginFlow(resources, session).complete(state, code))
            )(using resources.ioRuntime)
            .flatMap {
              case Left(error)    => Forbidden(describe(error)).map(clearStateCookie(_, secureCookies))
              case Right(session) =>
                TemporaryRedirect(Location(Uri.unsafeFromString("/"))).map { response =>
                  clearStateCookie(response, secureCookies).addCookie(
                    ResponseCookie(
                      ViewerLayer.SessionCookieName,
                      session.cookieValue,
                      maxAge = Some(SessionMaxAgeSeconds),
                      httpOnly = true,
                      secure = secureCookies,
                      sameSite = Some(SameSite.Lax),
                      path = Some("/")
                    )
                  )
                }
            }

      case GET -> Root / "callback" :? ErrorParam(error) +& ErrorDescriptionParam(description) =>
        val detail = description.fold(error)(d => s"$error ($d)")
        Forbidden(s"GHE rejected the login: $detail").map(clearStateCookie(_, secureCookies))

      // A browser logs out with its cookie, `horizon logout` with its `hzs_` bearer.
      case req @ POST -> Root / "logout" =>
        val bearerSession = req.headers
          .get[Authorization]
          .collect { case Authorization(Credentials.Token(AuthScheme.Bearer, token)) =>
            token
          }
          .flatMap(SessionToken.sessionFromBearer)
        val revoke =
          req.cookies
            .find(_.name == ViewerLayer.SessionCookieName)
            .map(_.content)
            .orElse(bearerSession) match {
            case None        => zio.ZIO.unit
            case Some(value) =>
              Bridge.task(
                resources.pool.use(session =>
                  UserSessions.sql(session, resources.sessionCipher).revoke(value)
                )
              )(using resources.ioRuntime)
          }
        revoke *> NoContent().map(clearSessionCookie(_, secureCookies))
    }

  private def clearStateCookie(response: Response[Task], secureCookies: Boolean): Response[Task] =
    response.addCookie(
      ResponseCookie(
        OAuthStateCookieName,
        "",
        maxAge = Some(0L),
        httpOnly = true,
        secure = secureCookies,
        sameSite = Some(SameSite.Lax),
        path = Some("/callback")
      )
    )

  private def clearSessionCookie(response: Response[Task], secureCookies: Boolean): Response[Task] =
    response.addCookie(
      ResponseCookie(
        ViewerLayer.SessionCookieName,
        "",
        maxAge = Some(0L),
        httpOnly = true,
        secure = secureCookies,
        sameSite = Some(SameSite.Lax),
        path = Some("/")
      )
    )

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
  private object ErrorParam extends QueryParamDecoderMatcher[String]("error")
  private object ErrorDescriptionParam
      extends OptionalQueryParamDecoderMatcher[String]("error_description")
}
