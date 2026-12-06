package horizon.browser

import scala.scalajs.js
import scala.scalajs.js.typedarray.{ArrayBuffer, Uint8Array}

import cats.effect.IO
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import org.scalajs.dom

import horizon.queries.{BrowserQueries, PersistedQuery}

/** The background's way to Horizon: a persisted query by hash (as `horizon lsp` sends one,
  * `GraphQLClient`), with the session as a bearer. The background has host permission for
  * Horizon, so the request needs no CORS, and it sends no cookies: the session is the only
  * credential.
  */
object HorizonClient {

  def run(settings: Settings, operation: String, variables: Json): IO[Answer] =
    BrowserQueries.all.find(_.operationName == operation) match {
      case None        => IO.pure(Answer.Failed(s"the extension has no query named $operation"))
      case Some(query) =>
        (settings.horizon, settings.session) match {
          case (Some(horizon), Some(session)) => send(horizon, session, query, variables)
          case _                              => IO.pure(Answer.NotSignedIn)
        }
    }

  private def send(
      horizon: Origin,
      session: Session,
      query: PersistedQuery,
      variables: Json
  ): IO[Answer] =
    sha256Hex(query.text)
      .flatMap { hash =>
        val body = Json.obj(
          "operationName" -> query.operationName.asJson,
          "variables"     -> variables,
          "extensions"    -> Json.obj(
            "persistedQuery" -> Json.obj("version" -> 1.asJson, "sha256Hash" -> hash.asJson)
          )
        )
        postJson(
          s"$horizon/api/graphql",
          body,
          Map("Authorization" -> s"Bearer ${session.token}")
        ).map {
          case Left(message) => Answer.Failed(message)
          case Right(json)   => answerOf(horizon, json)
        }
      }
      .handleError(error => Answer.Failed(s"Horizon at $horizon could not be reached: $error"))

  private def answerOf(horizon: Origin, json: Json): Answer = {
    val messages = json.hcursor
      .downField("errors")
      .as[List[Json]]
      .getOrElse(Nil)
      .map(_.hcursor.get[String]("message").getOrElse("unknown error"))
    if messages.isEmpty then Answer.Data(json.hcursor.downField("data").focus.getOrElse(Json.Null))
    else if messages.contains("PersistedQueryNotFound") then
      Answer.Failed(
        s"Horizon at $horizon does not know this extension's queries: it needs upgrading"
      )
    else Answer.Failed(messages.mkString("; "))
  }

  /** POSTs JSON and reads JSON back; a non-2xx answer is its status and the start of its
    * body, which is what Horizon puts its reason in.
    */
  def postJson(url: String, body: Json, headers: Map[String, String]): IO[Either[String, Json]] =
    IO.fromPromise(IO(dom.fetch(url, requestInit(body, headers)))).flatMap { response =>
      IO.fromPromise(IO(response.text())).map { text =>
        if !response.ok then Left(s"Horizon answered ${response.status}: ${text.take(300)}")
        else parse(text).left.map(_ => s"Horizon answered with something that is not JSON")
      }
    }

  private def requestInit(payload: Json, headers: Map[String, String]): dom.RequestInit = {
    val all = js.Dictionary(
      (headers ++ Map("Content-Type" -> "application/json", "Accept" -> "application/json")).toSeq*
    )
    new dom.RequestInit {
      method = dom.HttpMethod.POST
      this.headers = all
      body = payload.noSpaces
      credentials = dom.RequestCredentials.omit
    }
  }

  /** Lowercase hex SHA-256, from WebCrypto: the same digest `PersistedQuery.hash` takes on
    * the JVM, which the api keys its allowlist by.
    */
  def sha256Hex(text: String): IO[String] =
    IO.fromPromise(IO(dom.crypto.subtle.digest("SHA-256", new TextEncoder().encode(text))))
      .map { digest =>
        new Uint8Array(digest.asInstanceOf[ArrayBuffer]).toList
          .map(byte => f"${byte.toInt & 0xff}%02x")
          .mkString
      }
}
