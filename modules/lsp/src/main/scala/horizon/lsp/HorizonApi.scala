package horizon.lsp

import cats.effect.IO
import cats.syntax.all.*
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

/** One directory of a snapshot, by the path it was asked by. */
final case class TreeListing(path: String, entries: List[TreeEntry])

final case class HoverInfo(
    displayName: Option[String],
    signature: Option[String],
    documentation: List[String]
)

final case class SymbolHit(displayName: Option[String], kind: Option[Int], location: RemoteLocation)

/** What `horizon/searchText` asks Horizon, checked and with its defaults filled in. */
final case class TextQuery(
    query: String,
    regex: Boolean,
    caseSensitive: Boolean,
    repository: Option[RepoSlug],
    exclude: Option[RepoSlug],
    path: Option[String],
    first: Int
)

/** Where a text search matched: `location`'s range is empty, at the match's start. */
final case class TextHit(location: RemoteLocation, snippet: String)

final case class TextHits(hits: List[TextHit], truncated: Boolean, fileCount: Int)

/** Several files of one snapshot, or why there are none. */
enum SnapshotFiles {
  case NoRepository
  case NoSnapshot

  /** `files` by path; a path asked for that is not among them is not in the snapshot. */
  case Found(commitSha: String, files: Map[String, FileText])
}

/** Paths of one snapshot, from the repository root, and the commit it is of. */
final case class SnapshotPaths(commitSha: String, paths: List[String])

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

  /** Several directories of a snapshot in one request, `""` for the root, in the order
    * asked. `None` is no such snapshot.
    */
  def trees(repo: RepoSlug, revision: String, paths: List[String]): F[Option[List[TreeListing]]]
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
  def searchText(query: TextQuery): F[TextHits]

  /** `paths` of `repo` at `revision`, or at its default branch's head for none. */
  def files(repo: RepoSlug, revision: Option[String], paths: List[String]): F[SnapshotFiles]

  /** Up to `first` files of `repo` at `revision`, or at its default branch's head for none,
    * whose path contains `query`, shortest paths first. `None` is no such repository or
    * snapshot.
    */
  def findFiles(
      repo: RepoSlug,
      revision: Option[String],
      query: String,
      first: Int
  ): F[Option[SnapshotPaths]]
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

      def trees(
          repo: RepoSlug,
          revision: String,
          paths: List[String]
      ): IO[Option[List[TreeListing]]] =
        run(
          LspQueries.Trees,
          JsonObject(
            "owner"    -> repo.owner.asJson,
            "name"     -> repo.name.asJson,
            "revision" -> revision.asJson,
            "paths"    -> paths.asJson
          )
        ).flatMap(d => decodeAt[List[TreeListing]](at(d, "repository", "snapshot", "trees")))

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
            exclude.fold(Json.Null)(repoRef)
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

      def searchText(query: TextQuery): IO[TextHits] =
        run(
          LspQueries.SearchText,
          JsonObject(
            "query"         -> query.query.asJson,
            "regex"         -> query.regex.asJson,
            "caseSensitive" -> query.caseSensitive.asJson,
            "repository"    -> query.repository.fold(Json.Null)(repoRef),
            "exclude"       -> query.exclude.fold(Json.Null)(repoRef),
            "path"          -> query.path.asJson,
            "first"         -> query.first.asJson
          )
        ).flatMap(d => decode[TextHits](d.downField("searchText")))

      def files(
          repo: RepoSlug,
          revision: Option[String],
          paths: List[String]
      ): IO[SnapshotFiles] =
        run(
          LspQueries.FileTexts,
          JsonObject(
            "owner"    -> repo.owner.asJson,
            "name"     -> repo.name.asJson,
            "revision" -> revision.asJson,
            "paths"    -> paths.asJson
          )
        ).flatMap { d =>
          at(d, "repository").fold(IO.pure(SnapshotFiles.NoRepository)) { found =>
            at(found, "snapshot").fold(IO.pure(SnapshotFiles.NoSnapshot)) { snapshot =>
              (
                decode[String](snapshot.downField("commitSha")),
                decode[List[(String, FileText)]](snapshot.downField("documents"))
              ).mapN((commit, texts) => SnapshotFiles.Found(commit, texts.toMap))
            }
          }
        }

      def findFiles(
          repo: RepoSlug,
          revision: Option[String],
          query: String,
          first: Int
      ): IO[Option[SnapshotPaths]] =
        run(
          LspQueries.Files,
          JsonObject(
            "owner"    -> repo.owner.asJson,
            "name"     -> repo.name.asJson,
            "revision" -> revision.asJson,
            "query"    -> query.asJson,
            "first"    -> first.asJson
          )
        ).flatMap(d => decodeAt[SnapshotPaths](at(d, "repository", "snapshot")))
    }

  private def repoRef(repo: RepoSlug): Json =
    Json.obj("owner" -> repo.owner.asJson, "name" -> repo.name.asJson)

  private given Decoder[RemoteRange] =
    Decoder.forProduct4("startLine", "startCharacter", "endLine", "endCharacter")(RemoteRange.apply)

  private given Decoder[RemoteLocation] =
    Decoder.forProduct5("repoOwner", "repoName", "path", "commitSha", "range")(
      (owner: String, name: String, path: String, sha: String, range: RemoteRange) =>
        RemoteLocation(RepoSlug(owner, name), path, sha, range)
    )

  private given Decoder[FileText] = Decoder.forProduct2("text", "language")(FileText.apply)

  private given Decoder[TreeEntry]   = Decoder.forProduct2("path", "isDirectory")(TreeEntry.apply)
  private given Decoder[TreeListing] =
    Decoder.forProduct2("path", "entries")(TreeListing.apply)

  private given Decoder[HoverInfo] =
    Decoder.forProduct3("displayName", "signature", "documentation")(HoverInfo.apply)

  /** A document of `Snapshot.documents`, by its path. */
  private given Decoder[(String, FileText)] =
    Decoder.forProduct3("path", "language", "text")(
      (path: String, language: Option[String], text: String) => path -> FileText(text, language)
    )

  private given Decoder[SnapshotPaths] =
    Decoder.forProduct2("commitSha", "files")(SnapshotPaths.apply)

  private given Decoder[TextHit] =
    Decoder.forProduct7("repoOwner", "repoName", "path", "commitSha", "line", "column", "snippet")(
      (
          owner: String,
          name: String,
          path: String,
          sha: String,
          line: Int,
          column: Int,
          snippet: String
      ) =>
        TextHit(
          RemoteLocation(RepoSlug(owner, name), path, sha, RemoteRange(line, column, line, column)),
          snippet
        )
    )

  private given Decoder[TextHits] =
    Decoder.forProduct3("matches", "truncated", "fileCount")(TextHits.apply)
}
