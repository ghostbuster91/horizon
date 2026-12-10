package horizon.client

import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{ACursor, Decoder, Json, JsonObject}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.headers.{Accept, Authorization}
import org.http4s.{
  AuthScheme,
  Credentials as HttpCredentials,
  Headers,
  MediaType,
  Method,
  Request,
  Uri
}

import horizon.queries.PersistedQuery

final case class HorizonApiError(message: String) extends RuntimeException(message)

/** Horizon's GraphQL API as its editor and agent clients call it: by persisted-query hash
  * only, never by text, so a request is answered from the api's allowlist and does not
  * spend the ad-hoc budget (ADR 0010).
  */
trait GraphQLClient[F[_]] {

  /** The response's `data`; a non-2xx answer or any GraphQL error fails with
    * [[HorizonApiError]].
    */
  def run(query: PersistedQuery, variables: JsonObject): F[ACursor]
}

object GraphQLClient {

  private val MaxErrorBytes: Long = 4096L

  def endpoint(base: Uri): Uri =
    base.withPath(base.path.dropEndsWithSlash) / "api" / "graphql"

  /** `token` is the `hzs_` session bearer `horizon login` stores; without one, requests go
    * out anonymous and see public repositories only.
    */
  def instance(client: Client[IO], base: Uri, token: Option[String]): GraphQLClient[IO] =
    new GraphQLClient[IO] {

      private val target = endpoint(base)
      private val auth   = token.map(t => Authorization(HttpCredentials.Token(AuthScheme.Bearer, t)))

      def run(query: PersistedQuery, variables: JsonObject): IO[ACursor] = {
        val body = Json.obj(
          "operationName" -> query.operationName.asJson,
          "variables"     -> Json.fromJsonObject(variables),
          "extensions"    -> Json.obj(
            "persistedQuery" -> Json.obj("version" -> 1.asJson, "sha256Hash" -> query.hash.asJson)
          )
        )
        val request = Request[IO](Method.POST, target)
          .withHeaders(Headers(Accept(MediaType.application.json)) ++ Headers(auth.toList))
          .withEntity(body)
        client.run(request).use { response =>
          if !response.status.isSuccess then
            response.body
              .take(MaxErrorBytes)
              .through(fs2.text.utf8.decode)
              .compile
              .string
              .flatMap(text =>
                IO.raiseError(
                  HorizonApiError(s"Horizon answered ${response.status.code}: ${text.take(300)}")
                )
              )
          else
            response.as[Json].flatMap { json =>
              val errors   = json.hcursor.downField("errors").as[List[Json]].getOrElse(Nil)
              val messages =
                errors.map(_.hcursor.get[String]("message").getOrElse("unknown error"))
              if errors.isEmpty then IO.pure(json.hcursor.downField("data"))
              else if messages.contains("PersistedQueryNotFound") then
                IO.raiseError(
                  HorizonApiError(
                    s"${base.renderString} does not know the ${query.operationName} query as this horizon sends it: this horizon and the server are different versions, and the older of the two needs upgrading"
                  )
                )
              else IO.raiseError(HorizonApiError(messages.mkString("; ")))
            }
        }
      }
    }

  /** Follows `fields` down from `data`, stopping at the first `null` — the API's way of
    * saying "no such repository/snapshot/document", which callers treat as an empty answer.
    */
  def at(data: ACursor, fields: String*): Option[ACursor] =
    fields.foldLeft(Option(data)) { (cursor, field) =>
      cursor.map(_.downField(field)).filter(_.focus.exists(!_.isNull))
    }

  def decode[A: Decoder](cursor: ACursor): IO[A] =
    IO.fromEither(
      cursor.as[A].leftMap(e => HorizonApiError(s"unexpected response: ${e.getMessage}"))
    )

  def decodeAt[A: Decoder](cursor: Option[ACursor]): IO[Option[A]] =
    cursor.traverse(decode[A])
}
