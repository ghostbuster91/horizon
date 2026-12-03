package horizon.api.http

import cats.effect.IO
import org.http4s.headers.Authorization
import org.http4s.{AuthScheme, Credentials, Request}
import skunk.codec.all.*
import skunk.implicits.*
import zio.{Task, TaskLayer, ZIO, ZLayer}

import horizon.api.{AppResources, Bridge, RepoAccess, RequestIdentity, ViewerContext}
import horizon.auth.{AuthenticatedSession, SessionToken, UserSessions}
import horizon.db.{Codecs, GheRepoId}
import horizon.scip.RepoId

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
  *
  * Only a human gets `internal` and private repositories in its [[RepoAccess]] (ADR
  * 0015): every internal one, and those of Horizon's private repositories the viewer's
  * GHE grants cover, by GHE's own id for the repository where the row has one and by name
  * where it does not yet (ADR 0023). With no private repository indexed, GHE is not asked
  * at all. Anonymous
  * callers and CI bearers see public repositories only; a CI bearer reads its own upload's
  * job through `IngestResolver`, which checks the bearer against the repository instead.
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
          ViewerContext(
            bearer.fold(RequestIdentity.Anonymous)(RequestIdentity.Bearer(_)),
            RepoAccess.publicOnly
          )
        )
    }
  }

  private def authenticateHuman(resources: AppResources, cookieValue: String): Task[ViewerContext] =
    Bridge.task(
      resources.pool
        .use(session =>
          UserSessions.sql(session, resources.sessionCipher).authenticate(cookieValue)
        )
        .flatMap {
          case Some(session) =>
            accessOf(resources, session).map(ViewerContext(RequestIdentity.Human(session), _))
          case None => IO.pure(ViewerContext(RequestIdentity.Anonymous, RepoAccess.publicOnly))
        }
    )(using resources.dispatcher)

  private def accessOf(resources: AppResources, session: AuthenticatedSession): IO[RepoAccess] =
    resources.pool.use(_.execute(Statements.privateRepos)).flatMap { repos =>
      if repos.isEmpty then IO.pure(RepoAccess.signedIn(Set.empty))
      else
        resources.repoGrants.readablePrivate(session.userId, session.accessToken).map { granted =>
          RepoAccess.signedIn(repos.collect {
            case (id, gheId, fullName) if granted.covers(gheId, fullName) => id
          }.toSet)
        }
    }

  private object Statements {
    val privateRepos: skunk.Query[skunk.Void, (RepoId, Option[GheRepoId], String)] =
      sql"""SELECT id, ghe_repo_id, lower(ghe_org || '/' || ghe_name) FROM repo
             WHERE visibility = 'private'"""
        .query(Codecs.repoId *: Codecs.gheRepoId.opt *: text)
  }
}
