package horizon.viewer

import scala.scalajs.js

import cats.effect.IO
import cats.syntax.all.*
import io.circe.parser.parse
import io.circe.syntax.*
import io.circe.{ACursor, Decoder, Json}
import org.scalajs.dom

import horizon.queries.{BrowserQueries, PersistedQuery}

/** The viewer's way to Horizon: [[BrowserQueries]] by the hashes the api lists (ADR 0042),
  * to the API on the page's own origin, with the browser's session cookie.
  *
  * Every answer is `Left` with what to tell the person when the API refused or could not
  * be reached; nothing here throws past it.
  */
final class Api private (hashes: Map[String, String]) {
  import Api.*

  /** `Right(None)`: Horizon has no such file at that commit, or not for this viewer. */
  def file(address: Address): IO[Either[String, Option[File]]] =
    send(BrowserQueries.WebFile, variables(address)).map(_.flatMap(Api.file))

  def symbolAt(address: Address, token: Token): IO[Either[String, SymbolInfo]] =
    send(BrowserQueries.WebSymbolAt, variables(address).deepMerge(position(token))).map(
      _.flatMap { data =>
        val document = data.hcursor
          .downField("repository")
          .downField("snapshot")
          .downField(
            "document"
          )
        (
          decoded[Option[Hover]](document.downField("hover")),
          decoded[Option[List[Location]]](document.downField("definition"))
        ).mapN((hover, definitions) => SymbolInfo(hover, definitions.getOrElse(Nil)))
      }
    )

  def references(
      address: Address,
      token: Token,
      after: Option[String]
  ): IO[Either[String, ReferencesPage]] =
    send(
      BrowserQueries.WebReferences,
      variables(address)
        .deepMerge(position(token))
        .deepMerge(Json.obj("first" -> Viewer.PageSize.asJson, "after" -> after.asJson))
    ).map(_.flatMap { data =>
      val references = data.hcursor
        .downField("repository")
        .downField("snapshot")
        .downField("document")
        .downField("references")
      if references.focus.forall(_.isNull) then Right(ReferencesPage(0, Nil, None))
      else
        (
          decoded[Int](references.downField("totalCount")),
          decoded[List[Location]](references.downField("nodes")),
          decoded[Boolean](references.downField("pageInfo").downField("hasNextPage")),
          decoded[Option[String]](references.downField("pageInfo").downField("endCursor"))
        ).mapN((total, nodes, more, cursor) =>
          ReferencesPage(total, nodes, cursor.filter(_ => more))
        )
    })

  /** The request [[send]] posts: the query's name and the server's hash, never its text. */
  private[viewer] def body(query: PersistedQuery, variables: Json): Either[String, Json] =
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

  /** The queries the viewer sends: every one must be on the api's list. */
  val Queries: List[PersistedQuery] =
    List(BrowserQueries.WebFile, BrowserQueries.WebSymbolAt, BrowserQueries.WebReferences)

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

  /** `Left` unless the api has every query the viewer sends. The viewer ships with the api,
    * so one missing is a script left from another deploy, which a reload puts right.
    */
  private[viewer] def fromCatalog(catalog: Json): Either[String, Api] =
    catalog.hcursor
      .get[Map[String, String]]("queries")
      .leftMap(_ => "Horizon's list of queries is unreadable: reload the page.")
      .flatMap { hashes =>
        val missing = Queries.map(_.operationName).filterNot(hashes.contains)
        if missing.isEmpty then Right(new Api(hashes))
        else Left(s"Horizon has none of the queries ${missing.mkString(", ")}: reload the page.")
      }

  /** A `WebFile` answer's file: `None` when the repository, the snapshot or the document is
    * null, which is how the API says it has none of them, for this viewer.
    */
  private[viewer] def file(data: Json): Either[String, Option[File]] = {
    val snapshot = data.hcursor.downField("repository").downField("snapshot")
    val document = snapshot.downField("document")
    if document.focus.forall(_.isNull) then Right(None)
    else
      (
        decoded[String](snapshot.downField("commitSha")),
        decoded[Option[String]](snapshot.downField("ref")),
        decoded[Option[String]](document.downField("language")),
        decoded[String](document.downField("text")),
        decoded[Option[Boolean]](document.downField("tracked")),
        decoded[Option[String]](document.downField("hostUrl")),
        decoded[List[Occurrence]](document.downField("occurrences"))
      ).mapN(File.apply).map(Some(_))
  }

  /** The `data` of a GraphQL answer, or its errors' messages. */
  private[viewer] def answer(json: Json): Either[String, Json] = {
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

  private def variables(address: Address): Json =
    Json.obj(
      "owner"    -> address.owner.asJson,
      "name"     -> address.name.asJson,
      "revision" -> address.commit.asJson,
      "path"     -> address.path.asJson
    )

  private def position(token: Token): Json =
    Json.obj("line" -> token.line.asJson, "character" -> token.start.asJson)

  private def decoded[A: Decoder](cursor: ACursor): Either[String, A] =
    cursor
      .as[A]
      .leftMap(failure => s"Horizon answered in a shape this page does not know: $failure")

  private val catalogRequest: dom.RequestInit =
    new dom.RequestInit {
      method = dom.HttpMethod.GET
      headers = js.Dictionary("Accept" -> "application/json")
      credentials = dom.RequestCredentials.omit
    }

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
