package horizon.api.http

import scala.concurrent.duration.*

import org.http4s.headers.Origin
import org.http4s.server.middleware.CORS
import org.http4s.{HttpApp, Method, Uri}
import zio.Task
import zio.interop.catz.*

/** Optional CORS wrapper for browser frontends and GHE extensions.
  *
  * Fail-closed by default: when `allowedOrigins` is empty, no CORS headers are attached.
  * When configured (via `HORIZON_CORS_ALLOWED_ORIGINS`), only exact `scheme://host[:port]`
  * matches are permitted with credentials enabled so session cookies work cross-origin.
  */
object CorsPolicy {

  def parseOriginHost(raw: String): Either[String, Origin.Host] =
    Uri.fromString(raw.trim) match {
      case Left(err)  => Left(s"invalid CORS origin '$raw': ${err.details}")
      case Right(uri) =>
        (uri.scheme, uri.authority) match {
          case (Some(scheme), Some(authority)) if uri.path.isEmpty || uri.path == Uri.Path.Root =>
            Right(Origin.Host(scheme, authority.host, authority.port))
          case _ =>
            Left(s"CORS origin must be 'scheme://host[:port]' with no path, got '$raw'")
        }
    }

  def wrap(app: HttpApp[Task], allowedOrigins: Set[Origin.Host]): HttpApp[Task] =
    if allowedOrigins.isEmpty then app
    else
      CORS.policy
        .withAllowOriginHost(allowedOrigins.contains)
        .withAllowCredentials(true)
        .withAllowMethodsIn(Set(Method.GET, Method.POST, Method.OPTIONS))
        .withMaxAge(1.day)
        .httpApp(app)
}
