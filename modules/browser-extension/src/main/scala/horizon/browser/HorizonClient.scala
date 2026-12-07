package horizon.browser

import scala.scalajs.js

import cats.effect.IO
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import org.scalajs.dom

import horizon.queries.{BrowserQueries, PersistedQuery}

/** The background's way to Horizon: a persisted query by the hash Horizon lists for it
  * ([[QueryHashes]], ADR 0042), with the session as a bearer. The background has host permission for
  * Horizon, so the request needs no CORS, and it sends no cookies: the session is the only
  * credential.
  */
object HorizonClient {

  def run(
      hashes: QueryHashes,
      settings: Settings,
      operation: String,
      variables: Json
  ): IO[Answer] =
    BrowserQueries.all.find(_.operationName == operation) match {
      case None        => IO.pure(Answer.Failed(s"the extension has no query named $operation"))
      case Some(query) =>
        (settings.horizon, settings.session) match {
          case (Some(horizon), Some(session)) =>
            hashes.of(horizon, query).flatMap {
              case Left(message) => IO.pure(Answer.Failed(message))
              case Right(hash)   => send(horizon, session, query, hash, variables)
            }
          case _ => IO.pure(Answer.NotSignedIn)
        }
    }

  private def send(
      horizon: Origin,
      session: Session,
      query: PersistedQuery,
      hash: String,
      variables: Json
  ): IO[Answer] = {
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
    }.handleError(error => Answer.Failed(s"Horizon at $horizon could not be reached: $error"))
  }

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
}
