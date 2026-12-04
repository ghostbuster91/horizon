package horizon.api.http

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import org.http4s.{HttpRoutes, Request, Response}
import org.typelevel.ci.CIString
import scodec.bits.ByteVector
import skunk.Session
import zio.Task
import zio.interop.catz.*

import horizon.api.{AppResources, Bridge}
import horizon.auth.{GheRefGone, GheRepositoryEvent, GheWebhook}
import horizon.db.{GheRepoId, SnapshotId}
import horizon.ingest.{
  Followed,
  KnownRepo,
  RefRetirement,
  RepoIdentity,
  RepoVisibility,
  VisibilityChange
}

/** GHE's `repository` webhook (ADR 0021, 0023): what keeps a `repo` row in step with its
  * repository between uploads. `POST /webhooks/ghe`, mounted only when
  * `HORIZON_GHE_WEBHOOK_SECRET` is set.
  *
  *   - A delivery is GHE's only if its `X-Hub-Signature-256` is the HMAC of the body under
  *     that secret. Anything else is refused before the body is parsed.
  *   - A `repository` event is about the row with GHE's id for that repository. Its
  *     visibility is tightened to what GHE reports, never loosened; it takes the name GHE
  *     gives the repository now, if no other row has it; and it is hidden if GHE deleted
  *     the repository.
  *   - Nothing a delivery can do changes who reads a repository, except to hide it: a
  *     private row is granted by GHE's id, not by the name it is filed under. A delivery is
  *     a signed body with no nonce, so whoever captured one can send it again, and the
  *     most that does is hide a repository or put an old name back until its next upload.
  *   - A row no upload has given a GHE id yet is reached by name, and can only be hidden:
  *     it cannot follow a repository it is not known to be.
  *   - A `pull_request` event that closes a pull request, and a `delete` event for a
  *     branch, retire that ref's snapshot (ADR 0028): nothing more will be uploaded for it.
  *     Replayed, that costs a reopened pull request its snapshot until its next upload.
  *   - Every other event is acknowledged and ignored.
  */
object GheWebhookRoutes {

  /** A `repository` delivery is a few kilobytes. The cap is what an unauthenticated caller
    * can make this read and hash before being refused.
    */
  val MaxBodyBytes: Long = 1024L * 1024L

  private val LoggerName: String = "horizon.api.http.GheWebhookRoutes"

  private val dsl = Http4sDsl[Task]
  import dsl.*

  def routes(resources: AppResources, secret: ByteVector): HttpRoutes[Task] =
    HttpRoutes.of[Task] { case request @ POST -> Root / "webhooks" / "ghe" =>
      request.body.take(MaxBodyBytes + 1).compile.to(ByteVector).flatMap { body =>
        if body.size > MaxBodyBytes then PayloadTooLarge("delivery exceeds the size limit")
        else if !header(request, GheWebhook.SignatureHeader).exists(
            GheWebhook.signed(secret, body, _)
          )
        then Forbidden("missing or invalid signature")
        else
          header(request, GheWebhook.EventHeader) match {
            case Some(GheWebhook.RepositoryEvent)  => repository(resources, body)
            case Some(GheWebhook.PullRequestEvent) =>
              refGone(resources, body, GheWebhook.pullRequestEvent)
            case Some(GheWebhook.DeleteEvent) => refGone(resources, body, GheWebhook.deleteEvent)
            case Some(GheWebhook.PingEvent)   => Ok(Json.obj("status" -> "pong".asJson))
            case _                            => NoContent()
          }
      }
    }

  private def header(request: Request[Task], name: String): Option[String] =
    request.headers.get(CIString(name)).map(_.head.value)

  private def parsed(body: ByteVector): Either[String, Json] =
    body.decodeUtf8
      .leftMap(_.getMessage)
      .flatMap(io.circe.parser.parse(_).leftMap(_.message))

  /** A delivery that may finish a ref: `read` says which, or `None` for the many
    * deliveries of these events that finish nothing (a pull request opened, a tag deleted).
    */
  private def refGone(
      resources: AppResources,
      body: ByteVector,
      read: Json => Either[String, Option[GheRefGone]]
  ): Task[Response[Task]] =
    parsed(body) match {
      case Left(reason) => BadRequest(s"not JSON: $reason")
      case Right(json)  =>
        read(json) match {
          case Left(reason)      => BadRequest(reason)
          case Right(None)       => NoContent()
          case Right(Some(gone)) =>
            Bridge
              .task(retire(resources, gone))(using resources.runner)
              .flatMap(retired => Ok(Json.obj("retired" -> retired.size.asJson)))
        }
    }

  /** The row is found as a `repository` delivery's is: by GHE's id, and by name only when
    * no row has that id, which then reaches only a row with no id of its own (ADR 0023).
    */
  private def retire(resources: AppResources, gone: GheRefGone): IO[List[SnapshotId]] =
    resources.pool
      .use { session =>
        val retirement = RefRetirement.sql(session)
        val byName     =
          retirement.retireNamed(gone.repository.owner, gone.repository.name, gone.ref)
        gone.id match {
          case None        => byName
          case Some(gheId) =>
            RepoIdentity.sql(session).find(gheId).flatMap {
              case Some(row) => retirement.retireRow(row.id, gone.ref)
              case None      => byName
            }
        }
      }
      .flatTap(retired =>
        resources.runner
          .log(LoggerName)
          .info(
            s"GHE webhook: ${gone.repository.render} ${gone.ref} is finished, " +
              s"retired ${retired.size} snapshot(s)"
          )
          .whenA(retired.nonEmpty)
      )

  private def repository(resources: AppResources, body: ByteVector): Task[Response[Task]] =
    parsed(body) match {
      case Left(reason) => BadRequest(s"not JSON: $reason")
      case Right(json)  =>
        GheWebhook.repositoryEvent(json) match {
          case Left(reason) => BadRequest(reason)
          case Right(event) =>
            Bridge
              .task(record(resources, event))(using resources.runner)
              .flatMap(changes =>
                Ok(
                  Json.obj(
                    "hidden"  -> changes.collect { case Change.Hidden(v) => v.repository }.asJson,
                    "renamed" -> changes.collect { case Change.Renamed(from, to) =>
                      Json.obj("from" -> from.asJson, "to" -> to.asJson)
                    }.asJson
                  )
                )
              )
        }
    }

  private enum Change {
    case Hidden(change: VisibilityChange)
    case Renamed(from: String, to: String)
  }

  private def record(resources: AppResources, event: GheRepositoryEvent): IO[List[Change]] =
    resources.pool
      .use { session =>
        event.id match {
          case None        => byName(session, event)
          case Some(gheId) =>
            RepoIdentity.sql(session).find(gheId).flatMap {
              case Some(row) => byId(session, gheId, row, event)
              case None      => byName(session, event)
            }
        }
      }
      .flatTap(
        _.traverse_(change => resources.runner.log(LoggerName).info(describe(event, change)))
      )

  /** Horizon has the repository this delivery is about, by GHE's id (ADR 0023). */
  private def byId(
      session: Session[IO],
      gheId: GheRepoId,
      row: KnownRepo,
      event: GheRepositoryEvent
  ): IO[List[Change]] = {
    val visibility                                                     = RepoVisibility.sql(session)
    def hidden(change: IO[Option[VisibilityChange]]): IO[List[Change]] =
      change.map(_.map(Change.Hidden(_)).toList)
    if event.deleted then hidden(visibility.hideRow(row.id))
    else
      RepoIdentity
        .sql(session)
        .follow(gheId, event.repository.owner, event.repository.name)
        .flatMap {
          case Some(Followed.Renamed(_, from, to)) =>
            hidden(visibility.tightenRow(row.id, event.visibility))
              .map(Change.Renamed(from, to) :: _)
          // GHE gives this repository a name another row holds. Which of the two is right
          // is for an upload to say; until one does, this row is not shown under a name
          // GHE no longer gives it.
          case Some(Followed.NameTaken(_)) => hidden(visibility.hideRow(row.id))
          case _                           => hidden(visibility.tightenRow(row.id, event.visibility))
        }
  }

  /** No row has this delivery's GHE id, so it can only be about one that has none yet,
    * found by name and only ever hidden (ADR 0021). Retired names first: after a rename
    * the old row is hidden whether or not Horizon has the repository under its new name.
    */
  private def byName(session: Session[IO], event: GheRepositoryEvent): IO[List[Change]] = {
    val visibility = RepoVisibility.sql(session)
    for {
      retired  <- event.retired.traverse(name => visibility.hide(name.owner, name.name))
      standing <-
        event.standing.flatTraverse((name, now) => visibility.tighten(name.owner, name.name, now))
    } yield (retired.flatten ++ standing.toList).map(Change.Hidden(_))
  }

  private def describe(event: GheRepositoryEvent, change: Change): String =
    change match {
      case Change.Hidden(v) =>
        s"GHE webhook repository.${event.action}: ${v.repository} " +
          s"${v.from.wireName} -> ${v.to.wireName}"
      case Change.Renamed(from, to) =>
        s"GHE webhook repository.${event.action}: $from is now $to"
    }
}
