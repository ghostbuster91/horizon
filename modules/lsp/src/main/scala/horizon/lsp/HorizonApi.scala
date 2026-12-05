package horizon.lsp

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{ACursor, Decoder, Json, JsonObject}
import org.http4s.Uri
import org.http4s.client.Client

import horizon.client.GraphQLClient.{at, decode, decodeAt}
import horizon.client.{GraphQLClient, RepoSlug}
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

/** A file or directory directly in a snapshot's directory; `path` is from the repository root. */
final case class TreeEntry(path: String, isDirectory: Boolean)

final case class HoverInfo(
    displayName: Option[String],
    signature: Option[String],
    documentation: List[String]
)

final case class SymbolHit(displayName: Option[String], kind: Option[Int], location: RemoteLocation)

/** A list drained across pages, up to a cap: `truncated` says whether the cap cut it short. */
final case class Drained(locations: List[RemoteLocation], truncated: Boolean)

/** The part of Horizon's GraphQL API the language server uses, one method per persisted
  * query in [[LspQueries]]. `None`/empty answers mean "Horizon has nothing there" (an
  * unknown repository, an unindexed commit, no symbol at the position), never an error.
  */
trait HorizonApi[F[_]] {
  def viewer: F[String]
  def nearestSnapshot(repo: RepoSlug, commits: List[String]): F[Option[String]]
  def documentText(doc: DocumentRef): F[Option[FileText]]

  /** One directory of a snapshot, the root for no `path`. `None` is no such snapshot; a
    * directory nothing is indexed in is an empty list.
    */
  def tree(repo: RepoSlug, revision: String, path: Option[String]): F[Option[List[TreeEntry]]]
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
  private val MaxPages: Int = 50

  def instance(client: Client[IO], base: Uri, token: Option[String]): HorizonApi[IO] =
    new HorizonApi[IO] {

      private val graphql = GraphQLClient.instance(client, base, token)

      private def run(query: PersistedQuery, variables: JsonObject): IO[ACursor] =
        graphql.run(query, variables)

      private def docVars(doc: DocumentRef, line: Int, character: Int): JsonObject =
        JsonObject(
          "owner"     -> doc.repo.owner.asJson,
          "name"      -> doc.repo.name.asJson,
          "revision"  -> doc.revision.asJson,
          "path"      -> doc.path.asJson,
          "line"      -> line.asJson,
          "character" -> character.asJson
        )

      private def document(data: ACursor): Option[ACursor] =
        at(data, "repository", "snapshot", "document")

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

      def tree(
          repo: RepoSlug,
          revision: String,
          path: Option[String]
      ): IO[Option[List[TreeEntry]]] =
        run(
          LspQueries.Tree,
          JsonObject(
            "owner"    -> repo.owner.asJson,
            "name"     -> repo.name.asJson,
            "revision" -> revision.asJson,
            "path"     -> path.asJson
          )
        ).flatMap(d => decodeAt[List[TreeEntry]](at(d, "repository", "snapshot", "tree")))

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

        def loop(after: Option[String], pages: Int, acc: Vector[RemoteLocation]): IO[Drained] =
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
                  more    = hasNext && cursor.isDefined
                  result <-
                    if all.size > MaxLocations then
                      IO.pure(Drained(all.take(MaxLocations).toList, truncated = true))
                    else if all.size == MaxLocations then
                      IO.pure(Drained(all.toList, truncated = more))
                    else if more && nodes.nonEmpty && !after.contains(cursor.get) &&
                      pages < MaxPages
                    then loop(cursor, pages + 1, all)
                    else IO.pure(Drained(all.toList, truncated = more))
                } yield result
            }
          }

        loop(None, 1, Vector.empty)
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

  private given Decoder[TreeEntry] = Decoder.forProduct2("path", "isDirectory")(TreeEntry.apply)

  private given Decoder[HoverInfo] =
    Decoder.forProduct3("displayName", "signature", "documentation")(HoverInfo.apply)
}
