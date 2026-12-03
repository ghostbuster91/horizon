package horizon.api.http

import scala.concurrent.duration.*

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import org.http4s.HttpRoutes
import org.http4s.circe.*
import org.http4s.dsl.Http4sDsl
import skunk.codec.all.*
import skunk.implicits.*
import zio.Task
import zio.interop.catz.*

import horizon.api.{AppResources, Bridge}

/** Unauthenticated operational probe routes:
  *
  *   - `GET /healthz` — process liveness (never touches Postgres, so a transient DB blip
  *     never triggers a crash loop).
  *   - `GET /readyz` — readiness check verifying Postgres responds to `SELECT 1` within
  *     `readinessTimeout`.
  */
object HealthRoutes {

  val DefaultReadinessTimeout: FiniteDuration = 2.seconds

  private val dsl = Http4sDsl[Task]
  import dsl.*

  private val pingQuery = sql"SELECT 1".query(int4)

  def routes(
      resources: AppResources,
      readinessTimeout: FiniteDuration = DefaultReadinessTimeout
  ): HttpRoutes[Task] =
    HttpRoutes.of[Task] {
      case GET -> Root / "healthz" =>
        Ok(Json.obj("status" -> "ok".asJson))

      case GET -> Root / "readyz" =>
        val check: IO[Either[Throwable, Int]] =
          resources.pool
            .use(_.unique(pingQuery))
            .timeout(readinessTimeout)
            .attempt

        Bridge.task(check)(using resources.dispatcher).flatMap {
          case Right(_) =>
            Ok(Json.obj("status" -> "ready".asJson))
          case Left(error) =>
            val detail =
              Option(error.getMessage).filter(_.nonEmpty).getOrElse(error.getClass.getName)
            ServiceUnavailable(
              Json.obj("status" -> "unavailable".asJson, "detail" -> detail.asJson)
            )
        }
    }
}
