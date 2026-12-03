package horizon.api.http

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import org.http4s.{HttpRoutes, Request, Response}
import org.slf4j.LoggerFactory
import org.typelevel.ci.CIString
import scodec.bits.ByteVector
import zio.Task
import zio.interop.catz.*

import horizon.api.{AppResources, Bridge}
import horizon.auth.{GheRepositoryEvent, GheWebhook}
import horizon.ingest.{RepoVisibility, VisibilityChange}

/** GHE's `repository` webhook (ADR 0021): what keeps `repo.visibility` from going stale
  * between uploads. `POST /webhooks/ghe`, mounted only when `HORIZON_GHE_WEBHOOK_SECRET` is
  * set.
  *
  *   - A delivery is GHE's only if its `X-Hub-Signature-256` is the HMAC of the body under
  *     that secret. Anything else is refused before the body is parsed.
  *   - A `repository` event can only hide: the repository it names is tightened to the
  *     visibility GHE reports, never loosened, and a name GHE deleted, renamed or moved
  *     away is hidden outright. A delivery is a signed body with no nonce, so whoever
  *     captured one can send it again; replaying one that can only hide exposes nothing.
  *   - Every other event is acknowledged and ignored.
  */
object GheWebhookRoutes {

  /** A `repository` delivery is a few kilobytes. The cap is what an unauthenticated caller
    * can make this read and hash before being refused.
    */
  val MaxBodyBytes: Long = 1024L * 1024L

  private val logger = LoggerFactory.getLogger("horizon.api.http.GheWebhookRoutes")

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
            case Some(GheWebhook.RepositoryEvent) => repository(resources, body)
            case Some(GheWebhook.PingEvent)       => Ok(Json.obj("status" -> "pong".asJson))
            case _                                => NoContent()
          }
      }
    }

  private def header(request: Request[Task], name: String): Option[String] =
    request.headers.get(CIString(name)).map(_.head.value)

  private def repository(resources: AppResources, body: ByteVector): Task[Response[Task]] =
    body.decodeUtf8
      .leftMap(_.getMessage)
      .flatMap(io.circe.parser.parse(_).leftMap(_.message)) match {
      case Left(reason) => BadRequest(s"not JSON: $reason")
      case Right(json)  =>
        GheWebhook.repositoryEvent(json) match {
          case Left(reason) => BadRequest(reason)
          case Right(event) =>
            Bridge
              .task(record(resources, event))(using resources.ioRuntime)
              .flatMap(changes => Ok(Json.obj("hidden" -> changes.map(_.repository).asJson)))
        }
    }

  /** Retired names first: after a rename the old row is hidden whether or not Horizon has
    * the repository under its new name yet.
    */
  private def record(
      resources: AppResources,
      event: GheRepositoryEvent
  ): IO[List[VisibilityChange]] =
    resources.pool
      .use { session =>
        val visibility = RepoVisibility.sql(session)
        for {
          retired  <- event.retired.traverse(name => visibility.hide(name.owner, name.name))
          standing <- event.standing
                        .flatTraverse((name, now) => visibility.tighten(name.owner, name.name, now))
        } yield retired.flatten ++ standing.toList
      }
      .flatTap(
        _.traverse_(change =>
          IO(
            logger.info(
              s"GHE webhook repository.${event.action}: ${change.repository} " +
                s"${change.from.wireName} -> ${change.to.wireName}"
            )
          )
        )
      )
}
