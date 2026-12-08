package horizon.api.http

import java.nio.charset.StandardCharsets.UTF_8

import org.http4s.headers.{`Cache-Control`, `Content-Type`}
import org.http4s.{CacheDirective, Charset, Header, MediaType}
import org.typelevel.ci.*
import zio.{Task, ZIO}

/** A page the api serves from its own jar (ADR 0041, 0047): its HTML, its one script and
  * its one stylesheet, which the build links and copies under a prefix of the jar, read
  * once at startup.
  */
final case class PageAssets private (page: String, script: String, stylesheet: String)

object PageAssets {

  /** Fails when the build did not put them in the jar, rather than serving 404s later.
    * `what` names the page in that failure.
    */
  def load(prefix: String, script: String, stylesheet: String, what: String): Task[PageAssets] =
    for {
      page       <- read(prefix, "index.html", what)
      script     <- read(prefix, script, what)
      stylesheet <- read(prefix, stylesheet, what)
    } yield PageAssets(page, script, stylesheet)

  private def read(prefix: String, name: String, what: String): Task[String] =
    ZIO
      .attemptBlocking(Option(getClass.getClassLoader.getResourceAsStream(prefix + name)))
      .flatMap {
        case None =>
          ZIO.fail(
            IllegalStateException(s"$what's $name is not on the classpath ($prefix$name)")
          )
        case Some(stream) =>
          ZIO
            .attemptBlocking(new String(stream.readAllBytes(), UTF_8))
            .ensuring(ZIO.succeed(stream.close()))
      }

  /** Only what the page loads from its own origin, and requests to the API there. */
  val SecurityPolicy: Header.Raw =
    Header.Raw(
      ci"Content-Security-Policy",
      "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; " +
        "frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
    )

  val NoSniff: Header.Raw = Header.Raw(ci"X-Content-Type-Options", "nosniff")

  /** A new deploy's script must reach an open browser on its next load. */
  val Revalidate: `Cache-Control` = `Cache-Control`(CacheDirective.`no-cache`())

  val Html: `Content-Type` = `Content-Type`(MediaType.text.html, Charset.`UTF-8`)
}
