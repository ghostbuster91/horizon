package horizon.admin

import scala.scalajs.js

import cats.effect.IO
import cats.syntax.all.*
import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import org.scalajs.dom

import horizon.queries.{AdminQueries, LspQueries, PersistedQuery}

/** The panel's way to Horizon: [[AdminQueries]] by hash (as the extension and `horizon lsp`
  * send theirs), to the API on the page's own origin, with the browser's session cookie.
  *
  * The hashes are the server's ([[Api.load]]), so nothing here hashes a query, and the
  * API's own `PersistedQuery.hash` is the only digest there is.
  *
  * Every answer is `Left` with what to tell the person when the API refused or could not
  * be reached; nothing here throws past it.
  */
final class Api private (hashes: Map[String, String]) {
  import Api.*

  def viewer: IO[Either[String, String]] =
    send(LspQueries.Viewer, Json.obj()).map(
      _.flatMap(data => field[String](data, "viewer", "login"))
    )

  def unindexed(query: String): IO[Either[String, List[Library]]] =
    send(
      AdminQueries.UnindexedArtifacts,
      Json.obj(
        "query" -> Option(query.trim).filter(_.nonEmpty).asJson,
        "first" -> Panel.First.asJson
      )
    ).map(_.flatMap(field[List[Library]](_, "unindexedArtifacts")))

  def approvals: IO[Either[String, List[Approval]]] =
    send(AdminQueries.ApprovedArtifacts, Json.obj()).map(
      _.flatMap(field[List[Approval]](_, "approvedArtifacts"))
    )

  /** Always `true` once it went through: approving twice changes nothing. */
  def approve(library: Coordinates): IO[Either[String, Boolean]] =
    send(AdminQueries.ApproveArtifact, coordinates(library)).map(
      _.flatMap(field[Boolean](_, "approveArtifact"))
    )

  /** `false`: it was not approved. */
  def revoke(library: Coordinates): IO[Either[String, Boolean]] =
    send(AdminQueries.RevokeArtifactApproval, coordinates(library)).map(
      _.flatMap(field[Boolean](_, "revokeArtifactApproval"))
    )

  /** `false`: that version has no job that ended. */
  def retry(library: Coordinates, version: String): IO[Either[String, Boolean]] =
    send(
      AdminQueries.RetryArtifactIndex,
      coordinates(library).deepMerge(Json.obj("version" -> version.asJson))
    ).map(_.flatMap(field[Boolean](_, "retryArtifactIndex")))

  /** The request [[send]] posts: the query's name and the server's hash, never its text. */
  private[admin] def body(query: PersistedQuery, variables: Json): Either[String, Json] =
    hashes
      .get(query.operationName)
      .toRight(s"Horizon has no query ${query.operationName}: reload the page.")
      .map { hash =>
        Json.obj(
          "operationName" -> query.operationName.asJson,
          "variables"     -> variables,
          "extensions"    -> Json.obj(
            "persistedQuery" -> Json.obj("version" -> 1.asJson, "sha256Hash" -> hash.asJson)
          )
        )
      }

  private def send(query: PersistedQuery, variables: Json): IO[Either[String, Json]] =
    body(query, variables) match {
      case Left(message) => IO.pure(Left(message))
      case Right(json)   =>
        post(json)
          .map(_.flatMap(answer))
          .handleError(error => Left(s"Horizon could not be reached: ${error.getMessage}"))
    }
}

object Api {

  /** With the hashes the api registered its queries by (`PersistedQuery.CatalogPath`, ADR
    * 0042), asked once when the page starts.
    */
  def load: IO[Either[String, Api]] =
    IO.fromPromise(IO(dom.fetch(PersistedQuery.CatalogPath, catalogRequest)))
      .flatMap { response =>
        IO.fromPromise(IO(response.text())).map { text =>
          if !response.ok then Left(s"Horizon answered ${response.status} for its queries")
          else
            parse(text).leftMap(_ => "Horizon's list of queries is not JSON").flatMap(fromCatalog)
        }
      }
      .handleError(error => Left(s"Horizon could not be reached: ${error.getMessage}"))

  /** `Left` unless the api has every query the panel sends. The panel ships with the api,
    * so one missing is a script left from an older or newer deploy, which a reload puts
    * right.
    */
  private[admin] def fromCatalog(catalog: Json): Either[String, Api] =
    catalog.hcursor
      .get[Map[String, String]]("queries")
      .leftMap(_ => "Horizon's list of queries is unreadable: reload the page.")
      .flatMap { hashes =>
        val missing = AdminQueries.all.map(_.operationName).filterNot(hashes.contains)
        if missing.isEmpty then Right(new Api(hashes))
        else Left(s"Horizon has none of the queries ${missing.mkString(", ")}: reload the page.")
      }

  private val catalogRequest: dom.RequestInit =
    new dom.RequestInit {
      method = dom.HttpMethod.GET
      headers = js.Dictionary("Accept" -> "application/json")
      credentials = dom.RequestCredentials.omit
    }

  /** The `data` of a GraphQL answer, or its errors' messages. */
  private[admin] def answer(json: Json): Either[String, Json] = {
    val messages = json.hcursor
      .downField("errors")
      .as[List[Json]]
      .getOrElse(Nil)
      .map(_.hcursor.get[String]("message").getOrElse("unknown error"))
    if messages.contains("PersistedQueryNotFound") then
      Left("This page is older than the Horizon serving it: reload it.")
    else if messages.nonEmpty then Left(messages.mkString("; "))
    else json.hcursor.downField("data").focus.toRight("Horizon answered without data")
  }

  private def coordinates(library: Coordinates): Json =
    Json.obj("groupId" -> library.groupId.asJson, "artifactId" -> library.artifactId.asJson)

  private def field[A: Decoder](data: Json, path: String*): Either[String, A] =
    path
      .foldLeft(data.hcursor: io.circe.ACursor)(_.downField(_))
      .as[A]
      .leftMap(failure => s"Horizon answered in a shape this page does not know: $failure")

  private def post(body: Json): IO[Either[String, Json]] =
    IO.fromPromise(IO(dom.fetch("/api/graphql", request(body)))).flatMap { response =>
      IO.fromPromise(IO(response.text())).map { text =>
        if !response.ok then Left(s"Horizon answered ${response.status}: ${text.take(300)}")
        else parse(text).leftMap(_ => "Horizon answered with something that is not JSON")
      }
    }

  private def request(payload: Json): dom.RequestInit =
    new dom.RequestInit {
      method = dom.HttpMethod.POST
      headers = js.Dictionary(
        "Content-Type" -> "application/json",
        "Accept"       -> "application/json"
      )
      body = payload.noSpaces
      credentials = dom.RequestCredentials.`same-origin`
    }
}
