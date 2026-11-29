package horizon.lsp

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

import horizon.queries.{LspQueries, PersistedQuery}

/** 0-based, end-exclusive, as Horizon (and SCIP) report ranges. */
final case class RemoteRange(startLine: Int, startCharacter: Int, endLine: Int, endCharacter: Int)

final case class RemoteLocation(
    repo: RepoSlug,
    path: String,
    commitSha: String,
    range: RemoteRange
) {
  def uri: HorizonUri = HorizonUri(repo, commitSha, path)
}

/** A file in a snapshot: `revision` is a commit SHA, as everything the LSP asks about is. */
final case class DocumentRef(repo: RepoSlug, revision: String, path: String)

final case class FileText(text: String, language: Option[String])

final case class HoverInfo(
    displayName: Option[String],
    signature: Option[String],
    documentation: List[String]
)

final case class SymbolHit(displayName: Option[String], kind: Option[Int], location: RemoteLocation)

/** A list drained across pages, up to a cap: `truncated` says whether the cap cut it short. */
final case class Drained(locations: List[RemoteLocation], truncated: Boolean)

final case class HorizonApiError(message: String) extends RuntimeException(message)

/** The part of Horizon's GraphQL API the language server uses, one method per persisted
  * query in [[LspQueries]]. `None`/empty answers mean "Horizon has nothing there" (an
  * unknown repository, an unindexed commit, no symbol at the position), never an error.
  */
trait HorizonApi[F[_]] {
  def viewer: F[String]
  def nearestSnapshot(repo: RepoSlug, commits: List[String]): F[Option[String]]
  def documentText(doc: DocumentRef): F[Option[FileText]]
  def definition(doc: DocumentRef, line: Int, character: Int): F[List[RemoteLocation]]
  def references(doc: DocumentRef, line: Int, character: Int, exclude: Option[RepoSlug]): F[Drained]
  def implementations(
      doc: DocumentRef,
      line: Int,
      character: Int,
      exclude: Option[RepoSlug]
  ): F[Drained]
  def hover(doc: DocumentRef, line: Int, character: Int): F[Option[HoverInfo]]
  def searchSymbols(query: String, first: Int): F[List[SymbolHit]]
}

object HorizonApi {

  /** ADR 0010: references are drained up to this many locations, and the answer says when
    * it was cut short. Far more than anyone reads in an editor's list, few enough to arrive
    * in a couple of seconds.
    */
  val MaxLocations: Int = 2000

  /** Per page; the API's ceiling (`Pagination.MaxPageSize`). A references page is a page of
    * *files*, each with however many locations it holds.
    */
  private val PageSize: Int = 200

  def graphqlEndpoint(base: Uri): Uri = base.withPath(Uri.Path.unsafeFromString("/api/graphql"))

  def instance(client: Client[IO], base: Uri, token: Option[String]): HorizonApi[IO] =
    new HorizonApi[IO] {

      private val endpoint = graphqlEndpoint(base)

      /** Apollo's persisted-query request: the hash, never the text, so the request is
        * answered from the api's allowlist and is not counted as an ad-hoc query.
        */
      private def run(query: PersistedQuery, variables: JsonObject): IO[ACursor] = {
        val body = Json.obj(
          "operationName" -> query.operationName.asJson,
          "variables"     -> Json.fromJsonObject(variables),
          "extensions"    -> Json.obj(
            "persistedQuery" -> Json.obj("version" -> 1.asJson, "sha256Hash" -> query.hash.asJson)
          )
        )
        val auth    = token.map(t => Authorization(HttpCredentials.Token(AuthScheme.Bearer, t)))
        val request = Request[IO](Method.POST, endpoint)
          .withHeaders(Headers(Accept(MediaType.application.json)) ++ Headers(auth.toList))
          .withEntity(body)
        client.run(request).use { response =>
          if !response.status.isSuccess then
            response.bodyText.compile.string.flatMap(text =>
              IO.raiseError(
                HorizonApiError(s"Horizon answered ${response.status.code}: ${text.take(300)}")
              )
            )
          else
            response.as[Json].flatMap { json =>
              val errors = json.hcursor.downField("errors").as[List[Json]].getOrElse(Nil)
              if errors.isEmpty then IO.pure(json.hcursor.downField("data"))
              else
                IO.raiseError(
                  HorizonApiError(
                    errors
                      .map(_.hcursor.get[String]("message").getOrElse("unknown error"))
                      .mkString("; ")
                  )
                )
            }
        }
      }

      private def docVars(doc: DocumentRef, line: Int, character: Int): JsonObject =
        JsonObject(
          "owner"     -> doc.repo.owner.asJson,
          "name"      -> doc.repo.name.asJson,
          "revision"  -> doc.revision.asJson,
          "path"      -> doc.path.asJson,
          "line"      -> line.asJson,
          "character" -> character.asJson
        )

      /** Follows `fields` down from `data`, stopping at the first `null` — the API's way of
        * saying "no such repository/snapshot/document", which is an empty answer here.
        */
      private def at(data: ACursor, fields: String*): Option[ACursor] =
        fields.foldLeft(Option(data)) { (cursor, field) =>
          cursor.map(_.downField(field)).filter(_.focus.exists(!_.isNull))
        }

      private def document(data: ACursor): Option[ACursor] =
        at(data, "repository", "snapshot", "document")

      private def decode[A: Decoder](cursor: ACursor): IO[A] =
        IO.fromEither(
          cursor.as[A].leftMap(e => HorizonApiError(s"unexpected response: ${e.getMessage}"))
        )

      private def decodeAt[A: Decoder](cursor: Option[ACursor]): IO[Option[A]] =
        cursor.traverse(decode[A])

      def viewer: IO[String] =
        run(LspQueries.Viewer, JsonObject.empty).flatMap(d =>
          decode[String](d.downField("viewer").downField("login"))
        )

      def nearestSnapshot(repo: RepoSlug, commits: List[String]): IO[Option[String]] =
        run(
          LspQueries.NearestSnapshot,
          JsonObject(
            "owner"   -> repo.owner.asJson,
            "name"    -> repo.name.asJson,
            "commits" -> commits.asJson
          )
        ).flatMap(d => decodeAt[String](at(d, "repository", "nearestSnapshot", "commitSha")))

      def documentText(doc: DocumentRef): IO[Option[FileText]] =
        run(
          LspQueries.DocumentText,
          JsonObject(
            "owner"    -> doc.repo.owner.asJson,
            "name"     -> doc.repo.name.asJson,
            "revision" -> doc.revision.asJson,
            "path"     -> doc.path.asJson
          )
        ).flatMap(d => decodeAt[FileText](document(d)))

      def definition(doc: DocumentRef, line: Int, character: Int): IO[List[RemoteLocation]] =
        run(LspQueries.Definition, docVars(doc, line, character))
          .flatMap(d => decodeAt[List[RemoteLocation]](document(d).flatMap(at(_, "definition"))))
          .map(_.getOrElse(Nil))

      def references(
          doc: DocumentRef,
          line: Int,
          character: Int,
          exclude: Option[RepoSlug]
      ): IO[Drained] =
        drain(LspQueries.References, "references", docVars(doc, line, character), exclude)

      def implementations(
          doc: DocumentRef,
          line: Int,
          character: Int,
          exclude: Option[RepoSlug]
      ): IO[Drained] =
        drain(LspQueries.Implementations, "implementations", docVars(doc, line, character), exclude)

      /** Follows `pageInfo.endCursor` until the last page or [[MaxLocations]]. */
      private def drain(
          query: PersistedQuery,
          field: String,
          vars: JsonObject,
          exclude: Option[RepoSlug]
      ): IO[Drained] = {
        val base = vars
          .add("first", PageSize.asJson)
          .add(
            "exclude",
            exclude.fold(Json.Null)(r =>
              Json.obj("owner" -> r.owner.asJson, "name" -> r.name.asJson)
            )
          )

        def loop(after: Option[String], acc: Vector[RemoteLocation]): IO[Drained] =
          run(query, base.add("after", after.asJson)).flatMap { data =>
            document(data).flatMap(at(_, field)) match {
              case None             => IO.pure(Drained(acc.toList, truncated = false))
              case Some(connection) =>
                for {
                  nodes   <- decode[List[RemoteLocation]](connection.downField("nodes"))
                  hasNext <-
                    decode[Boolean](connection.downField("pageInfo").downField("hasNextPage"))
                  cursor <-
                    decode[Option[String]](connection.downField("pageInfo").downField("endCursor"))
                  all     = acc ++ nodes
                  result <-
                    if all.size >= MaxLocations then
                      IO.pure(Drained(all.take(MaxLocations).toList, truncated = true))
                    else if hasNext && cursor.isDefined then loop(cursor, all)
                    else IO.pure(Drained(all.toList, truncated = false))
                } yield result
            }
          }

        loop(None, Vector.empty)
      }

      def hover(doc: DocumentRef, line: Int, character: Int): IO[Option[HoverInfo]] =
        run(LspQueries.Hover, docVars(doc, line, character))
          .flatMap(d => decodeAt[HoverInfo](document(d).flatMap(at(_, "hover"))))

      def searchSymbols(query: String, first: Int): IO[List[SymbolHit]] =
        run(LspQueries.SearchSymbols, JsonObject("query" -> query.asJson, "first" -> first.asJson))
          .flatMap(d => decode[List[Json]](d.downField("searchSymbols").downField("nodes")))
          .map(_.flatMap { node =>
            val c = node.hcursor
            c.downField("definition").as[Option[RemoteLocation]].toOption.flatten.map { location =>
              SymbolHit(
                c.get[Option[String]]("displayName").toOption.flatten,
                c.get[Option[Int]]("kind").toOption.flatten,
                location
              )
            }
          })
    }

  private given Decoder[RemoteRange] =
    Decoder.forProduct4("startLine", "startCharacter", "endLine", "endCharacter")(RemoteRange.apply)

  private given Decoder[RemoteLocation] =
    Decoder.forProduct5("repoOwner", "repoName", "path", "commitSha", "range")(
      (owner: String, name: String, path: String, sha: String, range: RemoteRange) =>
        RemoteLocation(RepoSlug(owner, name), path, sha, range)
    )

  private given Decoder[FileText] = Decoder.forProduct2("text", "language")(FileText.apply)

  private given Decoder[HoverInfo] =
    Decoder.forProduct3("displayName", "signature", "documentation")(HoverInfo.apply)
}
