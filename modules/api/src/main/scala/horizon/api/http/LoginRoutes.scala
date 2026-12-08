package horizon.api.http

import java.net.{URLDecoder, URLEncoder}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

import org.http4s.*
import org.http4s.dsl.Http4sDsl
import org.http4s.headers.{Authorization, Location}
import org.http4s.implicits.*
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

  /** Where to land once signed in, between `/login` and `/callback`: one of [[safeNext]]'s
    * pages, never an address someone else chose (ADR 0047).
    */
  val NextCookieName: String = "horizon_login_next"

  /** `/login`, coming back to `next` once signed in, when [[safeNext]] allows it. */
  def loginFor(next: String): Uri =
    safeNext(next).fold(uri"/login")(page => uri"/login".withQueryParam("next", page))

  /** `raw` when it is one of Horizon's own pages a person is sent to sign in from: the
    * admin panel or a file in the viewer. Anything else, another origin above all (an open
    * redirect), lands on `/`.
    */
  def safeNext(raw: String): Option[String] =
    Option(raw).filter(page =>
      (page == "/admin" || page.startsWith("/view/")) && page.length <= 2048 &&
        !page.exists(c => c.isControl || c == '\\')
    )

  private val OAuthStateMaxAgeSeconds: Long = 600L
  private val SessionMaxAgeSeconds: Long    = UserSessions.Lifetime.toSeconds

  private val dsl = Http4sDsl[Task]
  import dsl.*

  def routes(resources: AppResources, secureCookies: Boolean = true): HttpRoutes[Task] =
    HttpRoutes.of[Task] {
      case GET -> Root / "login" :? NextParam(next) =>
        Bridge
          .task(loginFlow(resources).start)(using resources.runner)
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
            // Set for this attempt, or cleared: an abandoned attempt's page is not this one's.
            val page       = next.flatMap(safeNext)
            val nextCookie = ResponseCookie(
              NextCookieName,
              page.fold("")(URLEncoder.encode(_, UTF_8)),
              maxAge = Some(page.fold(0L)(_ => OAuthStateMaxAgeSeconds)),
              httpOnly = true,
              secure = secureCookies,
              sameSite = Some(SameSite.Lax),
              path = Some("/callback")
            )
            TemporaryRedirect(Location(uri))
              .map(response =>
                (stateCookie.toList :+ nextCookie).foldLeft(response)(_.addCookie(_))
              )
          }

      case req @ GET -> Root / "callback" :? StateParam(state) +& CodeParam(code) =>
        val cookieState = req.cookies.find(_.name == OAuthStateCookieName).map(_.content)
        val matches     = cookieState.exists(expected =>
          MessageDigest.isEqual(expected.getBytes(UTF_8), state.getBytes(UTF_8))
        )
        if !matches then Forbidden("OAuth state mismatch").map(clearStateCookie(_, secureCookies))
        else
          Bridge
            .task(loginFlow(resources).complete(state, code))(using resources.runner)
            .flatMap {
              case Left(error)    => Forbidden(describe(error)).map(clearStateCookie(_, secureCookies))
              case Right(session) =>
                val landing = req.cookies
                  .find(_.name == NextCookieName)
                  .flatMap(cookie =>
                    scala.util.Try(URLDecoder.decode(cookie.content, UTF_8)).toOption
                  )
                  .flatMap(safeNext)
                  .flatMap(page => Uri.fromString(page).toOption)
                  .getOrElse(uri"/")
                TemporaryRedirect(Location(landing)).map { response =>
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
              )(using resources.runner)
          }
        revoke *> NoContent().map(clearSessionCookie(_, secureCookies))
    }

  /** The next page goes with the state: both are for one login attempt only. */
  private def clearStateCookie(response: Response[Task], secureCookies: Boolean): Response[Task] =
    List(OAuthStateCookieName, NextCookieName).foldLeft(response) { (response, name) =>
      response.addCookie(
        ResponseCookie(
          name,
          "",
          maxAge = Some(0L),
          httpOnly = true,
          secure = secureCookies,
          sameSite = Some(SameSite.Lax),
          path = Some("/callback")
        )
      )
    }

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

  private def loginFlow(resources: AppResources): LoginFlow =
    LoginFlow.instance(resources.gheOAuth, resources.pool, resources.sessionCipher)

  private def describe(error: LoginError): String = error match {
    case LoginError.UnknownOrExpiredState => "login attempt expired or was not recognized"
    case LoginError.Rejected(err, desc)   =>
      s"GHE rejected the login: $err${desc.fold("")(d => s" ($d)")}"
    case LoginError.ProviderError(detail) => s"GHE login failed: $detail"
  }

  private object NextParam  extends OptionalQueryParamDecoderMatcher[String]("next")
  private object StateParam extends QueryParamDecoderMatcher[String]("state")
  private object CodeParam  extends QueryParamDecoderMatcher[String]("code")
  private object ErrorParam extends QueryParamDecoderMatcher[String]("error")
  private object ErrorDescriptionParam
      extends OptionalQueryParamDecoderMatcher[String]("error_description")
}
