package horizon.api.http

import org.http4s.headers.Authorization
import org.http4s.{AuthScheme, Credentials, Request}
import zio.{Task, TaskLayer, ZIO, ZLayer}

import horizon.api.{AppResources, Bridge, RequestIdentity, ViewerContext}
import horizon.auth.{SessionToken, UserSessions}

/** Builds [[ViewerContext]] from one incoming request — the one thing
  * `caliban.Http4sAdapter.provideSomeLayerFromRequest` needs, since that is the only hook
  * that sees the request's cookies and headers before the GraphQL environment is fixed.
  *
  * Cookie wins over a bearer header when both are present: a browser session is spec §5's
  * human path, and a request presenting both is more likely a confused client than a
  * deliberate CI job (CI never has a browser session to send).
  *
  * A bearer carrying a session (`hzs_…`, ADR 0010's editor login) is a human too, checked
  * exactly like the cookie; every other bearer is left for the CI path to validate.
  */
object ViewerLayer {

  val SessionCookieName: String = "horizon_session"

  def fromRequest(request: Request[Task], resources: AppResources): TaskLayer[ViewerContext] =
    ZLayer.fromZIO(resolve(request, resources))

  private[http] def resolve(
      request: Request[Task],
      resources: AppResources
  ): Task[ViewerContext] = {
    val cookie = request.cookies.find(_.name == SessionCookieName).map(_.content)
    val bearer = request.headers.get[Authorization].collect {
      case Authorization(Credentials.Token(AuthScheme.Bearer, token)) => token
    }
    cookie.orElse(bearer.flatMap(SessionToken.sessionFromBearer)) match {
      case Some(value) => authenticateHuman(resources, value)
      case None        =>
        ZIO.succeed(
          ViewerContext(bearer.fold(RequestIdentity.Anonymous)(RequestIdentity.Bearer(_)))
        )
    }
  }

  private def authenticateHuman(resources: AppResources, cookieValue: String): Task[ViewerContext] =
    Bridge
      .task(
        resources.pool.use(session =>
          UserSessions.sql(session, resources.sessionCipher).authenticate(cookieValue)
        )
      )(using resources.ioRuntime)
      .map {
        case Some(session) => ViewerContext(RequestIdentity.Human(session))
        case None          => ViewerContext(RequestIdentity.Anonymous)
      }
}
