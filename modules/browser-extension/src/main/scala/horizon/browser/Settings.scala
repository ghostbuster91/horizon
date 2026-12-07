package horizon.browser

import scala.scalajs.js
import scala.util.Try

import cats.effect.IO
import io.circe.parser.decode
import io.circe.syntax.*
import io.circe.{Codec, Decoder, Encoder}
import org.scalajs.dom.URL

/** A web origin, `scheme://host[:port]`, as `URL.origin` writes it: what the extension asks
  * host permission for and what it compares a page's origin with.
  */
opaque type Origin <: String = String

object Origin {

  /** What a person typed into the options page: a URL, an origin, or a host alone. Anything
    * beyond the origin (a path, a trailing slash) is dropped, since Horizon serves from its
    * root and GHE's repositories are at the root of its host.
    */
  def parse(raw: String): Either[String, Origin] = {
    val trimmed    = raw.trim
    val withScheme =
      if trimmed.contains("://") then trimmed else s"https://$trimmed"
    Try(new URL(withScheme)).toEither.left
      .map(_ => s"'$trimmed' is not a URL")
      .flatMap(url =>
        if trimmed.isEmpty then Left("an address is required")
        else if url.protocol != "https:" && url.protocol != "http:" then
          Left(s"'$trimmed' is not an http(s) address")
        else Right(url.origin)
      )
  }

  /** The origin of a page's address, which unlike [[parse]] assumes nothing. */
  def ofPage(url: String): Option[Origin] = Try(new URL(url).origin).toOption

  /** The match pattern for every page of the origin, as permissions and content scripts
    * take it. A port is left out: match patterns do not take one, and match any.
    */
  def pattern(origin: Origin): String = {
    val url = new URL(origin)
    s"${url.protocol}//${url.hostname}/*"
  }

  given Codec[Origin] =
    Codec.from(
      Decoder.decodeString.emap(parse),
      Encoder.encodeString.contramap(identity)
    )
}

/** `horizon login`'s session (ADR 0010, 0022), obtained by the options page's device flow:
  * an `hzs_` bearer and the GHE login it belongs to.
  */
final case class Session(token: String, login: String) derives Codec.AsObject

/** Where Horizon and GHE are, and who is signed in. */
final case class Settings(horizon: Option[Origin], ghe: Option[Origin], session: Option[Session])
    derives Codec.AsObject {

  /** Whether a page at `url` is of the configured GHE: its origin exactly, port included. */
  def isGhePage(url: String): Boolean = ghe.exists(ghe => Origin.ofPage(url).contains(ghe))
}

object Settings {

  val empty: Settings = Settings(None, None, None)

  private val Key: String = "settings"

  /** The extension's own storage, which a GHE page's scripts cannot read: the content
    * script never touches it, only the background and the options page.
    */
  def load: IO[Settings] =
    IO.fromPromise(IO(WebExtension.api.storage.local.get(js.Array(Key)))).map { items =>
      items
        .get(Key)
        .collect(
          Function.unlift(value =>
            (value: Any) match {
              case text: String => Some(text)
              case _            => None
            }
          )
        )
        .flatMap(text => decode[Settings](text).toOption)
        .getOrElse(empty)
    }

  def save(settings: Settings): IO[Unit] =
    IO.fromPromise(
      IO(WebExtension.api.storage.local.set(js.Dictionary(Key -> settings.asJson.noSpaces)))
    )
}
