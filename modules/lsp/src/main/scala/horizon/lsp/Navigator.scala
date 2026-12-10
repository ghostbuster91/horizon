package horizon.lsp

import java.net.URI
import java.nio.file.{Path as JPath, Paths}

import cats.data.NonEmptyList
import cats.effect.syntax.all.*
import cats.effect.{IO, Ref}
import cats.syntax.all.*

import horizon.client.{LineMap, RepoSlug, WorkspaceRepo}

/** Where a request lands once resolved: a document in some snapshot, the position in it,
  * and — for a workspace file — the workspace repository, whose own answers are left to the
  * language's server (ADR 0010's scope rule).
  */
final case class Located(
    doc: DocumentRef,
    line: Int,
    character: Int,
    workspace: Option[WorkspaceRepo]
)

final case class ReadFileResult(text: String, languageId: String)

/** One line of a directory listing: `uri` opens it, a [[HorizonDirectory]]'s for a directory. */
final case class DirectoryEntry(uri: String, name: String, isDirectory: Boolean)

/** A directory and what is directly in it, as `horizon/listFiles` lists it. */
final case class DirectoryListing(uri: String, entries: List[DirectoryEntry])

/** `horizon/searchText` as the editor asked it: repositories as `owner/name`, defaults unfilled. */
final case class TextSearchRequest(
    query: String,
    regex: Boolean,
    caseSensitive: Boolean,
    repository: Option[String],
    excludeRepository: Option[String],
    path: Option[String],
    limit: Option[Int]
)

/** One file `horizon/readFiles` was asked for, as asked. */
final case class FileRequest(repository: String, path: String, revision: Option[String])

/** A file read: `uri` is the `horizon:` document it is. */
final case class OpenedFile(uri: String, commit: String, text: String, languageId: String)

/** The answer for one [[FileRequest]]: the file, or why it was not read. */
final case class FileAnswer(repository: String, path: String, outcome: Either[String, OpenedFile])

/** `horizon/findFiles` as the editor asked it: the repository as `owner/name`, defaults unfilled. */
final case class FileSearchRequest(
    repository: String,
    query: String,
    revision: Option[String],
    limit: Option[Int]
)

/** A file found by its path: `uri` is the `horizon:` document it is. */
final case class FoundFile(uri: String, path: String)

/** What `horizon/findFiles` found, and the commit it searched. `truncated` says more files
  * matched than were asked for.
  */
final case class FoundFiles(commit: String, files: List[FoundFile], truncated: Boolean)

/** A request the editor got wrong, as opposed to one Horizon could not answer. */
final case class InvalidParams(message: String) extends RuntimeException(message)

/** ADR 0010's navigation logic, in terms of URIs and 0-based positions rather than LSP wire
  * types (those are [[LspServer]]'s job), so it can be exercised without a protocol.
  *
  *   - In a `horizon:` document — a file of another repository at an exact commit — every
  *     request is answered at full scope.
  *   - In a workspace file, only what lies in other repositories: a definition elsewhere,
  *     references and implementations with the workspace repository excluded on the
  *     server, and no hover. The position is translated from the buffer onto the newest
  *     indexed ancestor of `HEAD` first; an edited line has no answer.
  */
final class Navigator private (
    api: HorizonApi[IO],
    workspaces: List[WorkspaceRepo],
    buffers: Ref[IO, Map[String, String]],
    snapshots: Ref[IO, Map[JPath, Navigator.Resolved]],
    texts: Ref[IO, Map[DocumentRef, Option[FileText]]],
    warned: Ref[IO, Set[JPath]],
    notify: String => IO[Unit]
) {

  def opened(uri: String, text: String): IO[Unit]  = buffers.update(_.updated(uri, text))
  def changed(uri: String, text: String): IO[Unit] = buffers.update(_.updated(uri, text))
  def closed(uri: String): IO[Unit]                = buffers.update(_.removed(uri))

  def definition(uri: String, line: Int, character: Int): IO[List[RemoteLocation]] =
    locate(uri, line, character).flatMap {
      case None    => IO.pure(Nil)
      case Some(l) =>
        api
          .definition(l.doc, l.line, l.character)
          .map(locations => l.workspace.fold(locations)(outside(_, locations)))
    }

  def references(uri: String, line: Int, character: Int): IO[Drained] =
    locate(uri, line, character).flatMap {
      case None    => IO.pure(Drained(Nil, truncated = false))
      case Some(l) => api.references(l.doc, l.line, l.character, l.workspace.map(_.slug))
    }

  def implementations(uri: String, line: Int, character: Int): IO[List[RemoteLocation]] =
    locate(uri, line, character).flatMap {
      case None    => IO.pure(Nil)
      case Some(l) =>
        api
          .implementations(l.doc, l.line, l.character, l.workspace.map(_.slug))
          // The exclusion is by the repository declaring the edge; an implementor defined in
          // two repositories can still resolve to the workspace's copy.
          .map(d => l.workspace.fold(d.locations)(outside(_, d.locations)))
    }

  /** Workspace files get no hover: their server answers it from live compiler state. */
  def hover(uri: String, line: Int, character: Int): IO[Option[HoverInfo]] =
    HorizonUri.parse(uri) match {
      case None         => IO.pure(None)
      case Some(remote) => api.hover(Navigator.refOf(remote), line, character)
    }

  def workspaceSymbols(query: String): IO[List[SymbolHit]] =
    if query.trim.isEmpty then IO.pure(Nil)
    else
      api
        .searchSymbols(query, Navigator.SymbolSearchLimit)
        .map(_.filterNot(hit => workspaces.exists(_.slug.sameAs(hit.location.repo))))

  /** `horizon/readFile`: the contents of a `horizon:` document, for the editor to show. */
  def readFile(uri: String): IO[Option[ReadFileResult]] =
    HorizonUri.parse(uri) match {
      case None         => IO.pure(None)
      case Some(remote) =>
        snapshotText(Navigator.refOf(remote)).map(
          _.map(file => ReadFileResult(file.text, Navigator.languageId(remote.path, file.language)))
        )
    }

  /** `horizon/listFiles`: what is directly in a `horizon:` directory, directories first.
    * Only indexed files are known, so a directory holds what the indexer read under it.
    */
  def listFiles(uri: String): IO[Option[List[DirectoryEntry]]] =
    HorizonDirectory.parse(uri) match {
      case None      => IO.pure(None)
      case Some(dir) =>
        api.tree(dir.repo, dir.commitSha, dir.path).map(_.map(Navigator.entriesOf(dir, _)))
    }

  /** `horizon/listAncestors`: every directory a file or directory is in, the root first, each
    * listed as `listFiles` lists it, in one request to Horizon. A directory is not among its
    * own, and the root is in none. `None` is no such snapshot, or not a `horizon:` URI.
    */
  def listAncestors(uri: String): IO[Option[List[DirectoryListing]]] =
    Navigator.ancestorsOf(uri) match {
      case None                    => IO.pure(None)
      case Some(Nil)               => IO.pure(Some(Nil))
      case Some(dirs @ (dir :: _)) =>
        api
          .trees(dir.repo, dir.commitSha, dirs.map(_.path.getOrElse("")))
          .map(_.map { listings =>
            val byPath = listings.map(listing => listing.path -> listing.entries).toMap
            dirs.map(dir =>
              DirectoryListing(
                dir.render,
                Navigator.entriesOf(dir, byPath.getOrElse(dir.path.getOrElse(""), Nil))
              )
            )
          })
    }

  /** `horizon/searchText`: Horizon's text search, across repositories' default branches. */
  def searchText(request: TextSearchRequest): IO[TextHits] =
    for {
      _ <- IO.raiseWhen(request.query.trim.length < Navigator.MinTextQuery)(
             InvalidParams(s"the query must be at least ${Navigator.MinTextQuery} characters")
           )
      repository <- request.repository.flatMap(Navigator.nonBlank).traverse(Navigator.slugOrFail)
      exclude    <-
        request.excludeRepository.flatMap(Navigator.nonBlank).traverse(Navigator.slugOrFail)
      hits <- api.searchText(
                TextQuery(
                  request.query,
                  request.regex,
                  request.caseSensitive,
                  repository,
                  exclude,
                  request.path.flatMap(Navigator.nonBlank),
                  request.limit
                    .getOrElse(Navigator.DefaultTextMatches)
                    .max(1)
                    .min(Navigator.MaxTextMatches)
                )
              )
    } yield hits

  /** `horizon/readFiles`: one request to Horizon per repository and revision, the groups in
    * parallel, the answers in the order asked. What is wrong with one file (a malformed
    * repository, no such snapshot or file) is that file's answer; only failing to reach
    * Horizon fails them all.
    */
  def readFiles(files: List[FileRequest]): IO[List[FileAnswer]] =
    IO.raiseWhen(files.size > Navigator.MaxReadFiles)(
      InvalidParams(
        s"at most ${Navigator.MaxReadFiles} files in one request (${files.size} asked)"
      )
    ) *> {
      val parsed  = files.zipWithIndex.map((asked, index) => Navigator.wanted(index, asked))
      val refused = parsed.collect { case Left(answer) => answer }
      val groups  = parsed
        .collect { case Right(want) => want }
        .groupByNel(want =>
          (want.repo.owner.toLowerCase, want.repo.name.toLowerCase, want.revision)
        )
        .values
        .toList
      groups
        .parTraverseN(Navigator.MaxReadGroups)(readGroup)
        .map(read => (refused ++ read.flatMap(_.toList)).sortBy(_._1).map(_._2))
    }

  /** Files of one repository at one revision. No revision is the default branch's head, or
    * for a workspace's own repository the newest indexed ancestor of its `HEAD`.
    */
  private def readGroup(
      group: NonEmptyList[Navigator.Wanted]
  ): IO[NonEmptyList[(Int, FileAnswer)]] = {
    val repo = group.head.repo
    for {
      revision <- revisionOf(repo, group.head.revision)
      found    <- api.files(repo, revision, group.toList.map(_.path).distinct)
      // Each by the slug it was asked by, which is the URI `horizon/readFile` gets back.
      _ <- found match {
             case SnapshotFiles.Found(commit, texts) =>
               group.traverse_(want =>
                 texts
                   .get(want.path)
                   .traverse_(text =>
                     remember(DocumentRef(want.repo, commit.toLowerCase, want.path), Some(text))
                   )
               )
             case _ => IO.unit
           }
    } yield group.map(want => want.index -> Navigator.answer(want, revision, found))
  }

  /** `horizon/findFiles`: the files of one snapshot whose path contains the query, shortest
    * paths first, each by the URI that opens it, and whether more matched than the limit.
    * The snapshot is the one `readFiles` reads for the same repository and revision. `None`
    * is no such repository or snapshot.
    */
  def findFiles(request: FileSearchRequest): IO[Option[FoundFiles]] =
    for {
      repo <- Navigator.slugOrFail(request.repository)
      query = request.query.trim
      _    <- IO.raiseWhen(query.length < Navigator.MinFileQuery)(
             InvalidParams(s"the query must be at least ${Navigator.MinFileQuery} characters")
           )
      revision <- revisionOf(repo, request.revision.flatMap(Navigator.nonBlank))
      limit     = request.limit
                .getOrElse(Navigator.DefaultFoundFiles)
                .max(1)
                .min(Navigator.MaxFoundFiles)
      // One more than wanted, where Horizon gives as many: Horizon does not say whether
      // more matched, and the one more does.
      found <- api.findFiles(repo, revision, query, (limit + 1).min(Navigator.MaxFoundFiles))
    } yield found.map(snapshot =>
      FoundFiles(
        snapshot.commitSha,
        snapshot.paths
          .take(limit)
          .map(path =>
            FoundFile(HorizonUri(repo, snapshot.commitSha.toLowerCase, path).render, path)
          ),
        // A full list at the ceiling may be all there is; that cannot be told from here.
        truncated = snapshot.paths.size > limit || snapshot.paths.size >= Navigator.MaxFoundFiles
      )
    )

  /** The revision to ask Horizon for: the one asked, else for a workspace's own repository
    * the newest indexed ancestor of its `HEAD`, else none, the default branch's head.
    */
  private def revisionOf(repo: RepoSlug, asked: Option[String]): IO[Option[String]] =
    asked.fold(workspaces.find(_.slug.sameAs(repo)).flatTraverse(snapshotOf))(rev =>
      IO.pure(Some(rev))
    )

  private def outside(
      workspace: WorkspaceRepo,
      locations: List[RemoteLocation]
  ): List[RemoteLocation] =
    locations.filterNot(_.repo.sameAs(workspace.slug))

  private def locate(uri: String, line: Int, character: Int): IO[Option[Located]] =
    HorizonUri.parse(uri) match {
      case Some(remote) => IO.pure(Some(Located(Navigator.refOf(remote), line, character, None)))
      case None         =>
        Navigator
          .filePath(uri)
          .flatMap(file =>
            workspaces.collectFirstSome(ws => ws.relativePath(file).map(ws -> _))
          ) match {
          case None                    => IO.pure(None)
          case Some((workspace, path)) => locateInWorkspace(uri, workspace, path, line, character)
        }
    }

  private def locateInWorkspace(
      uri: String,
      workspace: WorkspaceRepo,
      path: String,
      line: Int,
      character: Int
  ): IO[Option[Located]] =
    snapshotOf(workspace).flatMap {
      case None         => IO.pure(None)
      case Some(commit) =>
        val doc = DocumentRef(workspace.slug, commit, path)
        (snapshotText(doc), bufferText(uri, workspace)).tupled.map {
          case (Some(indexed), Some(buffer)) =>
            val map =
              if indexed.text.isEmpty then LineMap.identity
              else LineMap.between(indexed.text, buffer)
            map
              .toSnapshot(line)
              .map(Located(doc, _, character, Some(workspace)))
          case _ => None
        }
    }

  /** The open buffer, or the file on disk for a request about a file the editor has not
    * opened (a reference list's entry, say). Symlinks resolving outside the workspace or
    * into `.git` are refused.
    */
  private def bufferText(uri: String, workspace: WorkspaceRepo): IO[Option[String]] =
    buffers.get.map(_.get(uri)).flatMap {
      case some @ Some(_) => IO.pure(some)
      case None           =>
        Navigator.filePath(uri).flatTraverse { file =>
          val rootPath      = fs2.io.file.Path.fromNioPath(workspace.root)
          val candidatePath = fs2.io.file.Path.fromNioPath(file)
          (fs2.io.file.Files[IO].realPath(rootPath), fs2.io.file.Files[IO].realPath(candidatePath))
            .flatMapN { (realRoot, realFile) =>
              val inGit = realRoot.relativize(realFile).names.exists(_.toString == ".git")
              if !realFile.startsWith(realRoot) || inGit then IO.pure(None)
              else
                fs2.io.file
                  .Files[IO]
                  .isRegularFile(realFile)
                  .ifM(
                    fs2.io.file.Files[IO].readUtf8(realFile).compile.string.map(Option(_)),
                    IO.pure(None)
                  )
            }
            .handleError(_ => None)
        }
    }

  private def snapshotText(doc: DocumentRef): IO[Option[FileText]] =
    texts.get.map(_.get(doc)).flatMap {
      case Some(cached) => IO.pure(cached)
      case None         =>
        api.documentText(doc).flatTap(remember(doc, _))
    }

  // A snapshot is immutable, so an entry never goes stale; the bound only caps memory.
  private def remember(doc: DocumentRef, text: Option[FileText]): IO[Unit] =
    texts.update(m =>
      (if m.size >= Navigator.MaxCachedTexts then Map.empty else m).updated(doc, text)
    )

  /** The commit to answer a workspace from, re-asked only when `HEAD` has moved. */
  private def snapshotOf(workspace: WorkspaceRepo): IO[Option[String]] =
    WorkspaceRepo.head(workspace).flatMap {
      case None       => IO.pure(None)
      case Some(head) =>
        snapshots.get.map(_.get(workspace.root)).flatMap {
          case Some(resolved) if resolved.head == head => IO.pure(resolved.snapshot)
          case _                                       =>
            WorkspaceRepo
              .headAncestry(workspace)
              .flatMap(api.nearestSnapshot(workspace.slug, _))
              .flatTap { found =>
                snapshots.update(_.updated(workspace.root, Navigator.Resolved(head, found))) *>
                  found.fold(warnOnce(workspace))(_ => IO.unit)
              }
        }
    }

  private def warnOnce(workspace: WorkspaceRepo): IO[Unit] =
    warned.modify(seen => (seen + workspace.root, seen.contains(workspace.root))).flatMap {
      case true  => IO.unit
      case false =>
        notify(
          s"Horizon has no index of ${workspace.slug.render} at HEAD or its last " +
            s"${WorkspaceRepo.MaxAncestry} first-parent ancestors; cross-repository navigation is off for this workspace."
        )
    }
}

object Navigator {

  private final case class Resolved(head: String, snapshot: Option[String])

  val SymbolSearchLimit: Int = 100

  private val MaxCachedTexts: Int = 256

  private val MinTextQuery: Int       = 3
  private val DefaultTextMatches: Int = 50

  /** The API's `searchText` ceiling. */
  private val MaxTextMatches: Int = 200

  /** The API's `Snapshot.documents` ceiling, so one group is always one request. */
  val MaxReadFiles: Int = 100

  private val MaxReadGroups: Int = 4

  /** The API's `Snapshot.files` floor: a shorter query finds nothing there. */
  private val MinFileQuery: Int      = 2
  private val DefaultFoundFiles: Int = 50

  /** The API's `Snapshot.files` ceiling. */
  private val MaxFoundFiles: Int = 200

  /** A [[FileRequest]] that names a repository and a path, with its place in the request. */
  private final case class Wanted(
      index: Int,
      asked: FileRequest,
      repo: RepoSlug,
      path: String,
      revision: Option[String]
  )

  private def wanted(index: Int, asked: FileRequest): Either[(Int, FileAnswer), Wanted] =
    (for {
      repo <- slug(asked.repository)
                .toRight(s"the repository must be owner/name, not '${asked.repository}'")
      path <- Some(asked.path.stripPrefix("/"))
                .filter(_.nonEmpty)
                .toRight("name the file's path from the repository root")
    } yield Wanted(index, asked, repo, path, asked.revision.flatMap(nonBlank))).left
      .map(reason => index -> FileAnswer(asked.repository, asked.path, Left(reason)))

  private def answer(want: Wanted, revision: Option[String], found: SnapshotFiles): FileAnswer = {
    val repo    = want.repo.render
    val outcome = found match {
      case SnapshotFiles.NoRepository =>
        Left(s"Horizon has no repository $repo, or you cannot see it")
      case SnapshotFiles.NoSnapshot =>
        Left(
          revision.fold(s"Horizon has no snapshot of $repo's default branch")(rev =>
            s"Horizon has no snapshot of $repo at $rev"
          )
        )
      case SnapshotFiles.Found(commit, files) =>
        files
          .get(want.path)
          .toRight(s"${want.path} is not among the files Horizon has of $repo at $commit")
          .map(file =>
            OpenedFile(
              HorizonUri(want.repo, commit.toLowerCase, want.path).render,
              commit,
              file.text,
              languageId(want.path, file.language)
            )
          )
    }
    FileAnswer(want.asked.repository, want.asked.path, outcome)
  }

  private def slug(raw: String): Option[RepoSlug] =
    raw.trim.split('/').toList match {
      case owner :: name :: Nil if owner.nonEmpty && name.nonEmpty => Some(RepoSlug(owner, name))
      case _                                                       => None
    }

  private def slugOrFail(raw: String): IO[RepoSlug] =
    slug(raw).liftTo[IO](InvalidParams(s"a repository must be owner/name, not '$raw'"))

  private def nonBlank(raw: String): Option[String] = Some(raw.trim).filter(_.nonEmpty)

  def instance(
      api: HorizonApi[IO],
      workspaces: List[WorkspaceRepo],
      notify: String => IO[Unit]
  ): IO[Navigator] =
    (
      Ref.of[IO, Map[String, String]](Map.empty),
      Ref.of[IO, Map[JPath, Resolved]](Map.empty),
      Ref.of[IO, Map[DocumentRef, Option[FileText]]](Map.empty),
      Ref.of[IO, Set[JPath]](Set.empty)
    ).mapN((buffers, snapshots, texts, warned) =>
      new Navigator(api, workspaces, buffers, snapshots, texts, warned, notify)
    )

  def refOf(uri: HorizonUri): DocumentRef = DocumentRef(uri.repo, uri.commitSha, uri.path)

  /** The directories a `horizon:` file or directory is in, the root first. */
  def ancestorsOf(uri: String): Option[List[HorizonDirectory]] = {
    val located =
      HorizonDirectory
        .parse(uri)
        .map(dir => (dir.repo, dir.commitSha, dir.path.getOrElse("")))
        .orElse(HorizonUri.parse(uri).map(file => (file.repo, file.commitSha, file.path)))
    located.map { (repo, commitSha, path) =>
      path.split('/').toList.filter(_.nonEmpty) match {
        case Nil      => Nil
        case segments =>
          segments.init.inits.toList.reverse.map(above =>
            HorizonDirectory(repo, commitSha, Option.when(above.nonEmpty)(above.mkString("/")))
          )
      }
    }
  }

  /** A directory's entries as `horizon/listFiles` answers them: directories first, by name. */
  private def entriesOf(dir: HorizonDirectory, entries: List[TreeEntry]): List[DirectoryEntry] =
    entries
      .filter(_.path.nonEmpty)
      .map(entryOf(dir, _))
      .sortBy(entry => (!entry.isDirectory, entry.name))

  private def entryOf(dir: HorizonDirectory, entry: TreeEntry): DirectoryEntry = {
    val name = entry.path.substring(entry.path.lastIndexOf('/') + 1)
    val uri  =
      if entry.isDirectory then HorizonDirectory(dir.repo, dir.commitSha, Some(entry.path)).render
      else HorizonUri(dir.repo, dir.commitSha, entry.path).render
    DirectoryEntry(uri, name, entry.isDirectory)
  }

  def filePath(uri: String): Option[JPath] =
    Either
      .catchNonFatal(URI.create(uri))
      .toOption
      .filter(u => Option(u.getScheme).contains("file"))
      .flatMap(u => Either.catchNonFatal(Paths.get(u).toAbsolutePath.normalize).toOption)

  private val SafeLanguageId = "^[a-zA-Z0-9_+-]+$".r

  private val LanguageByFileName: Map[String, String] = Map(
    "dockerfile"  -> "dockerfile",
    "makefile"    -> "makefile",
    "gnumakefile" -> "makefile",
    "jenkinsfile" -> "groovy"
  )

  private val LanguageByExtension: Map[String, String] = Map(
    "scala"      -> "scala",
    "sbt"        -> "scala",
    "sc"         -> "scala",
    "java"       -> "java",
    "kt"         -> "kotlin",
    "kts"        -> "kotlin",
    "yml"        -> "yaml",
    "yaml"       -> "yaml",
    "md"         -> "markdown",
    "markdown"   -> "markdown",
    "py"         -> "python",
    "pyi"        -> "python",
    "js"         -> "javascript",
    "mjs"        -> "javascript",
    "cjs"        -> "javascript",
    "jsx"        -> "javascriptreact",
    "ts"         -> "typescript",
    "mts"        -> "typescript",
    "cts"        -> "typescript",
    "tsx"        -> "typescriptreact",
    "rs"         -> "rust",
    "rb"         -> "ruby",
    "sh"         -> "shellscript",
    "bash"       -> "shellscript",
    "zsh"        -> "shellscript",
    "cs"         -> "csharp",
    "fs"         -> "fsharp",
    "fsi"        -> "fsharp",
    "fsx"        -> "fsharp",
    "cc"         -> "cpp",
    "cpp"        -> "cpp",
    "cxx"        -> "cpp",
    "hpp"        -> "cpp",
    "hxx"        -> "cpp",
    "hh"         -> "cpp",
    "c"          -> "c",
    "h"          -> "c",
    "pl"         -> "perl",
    "pm"         -> "perl",
    "ps1"        -> "powershell",
    "psm1"       -> "powershell",
    "clj"        -> "clojure",
    "cljs"       -> "clojure",
    "cljc"       -> "clojure",
    "edn"        -> "clojure",
    "ex"         -> "elixir",
    "exs"        -> "elixir",
    "erl"        -> "erlang",
    "hrl"        -> "erlang",
    "hs"         -> "haskell",
    "ml"         -> "ocaml",
    "mli"        -> "ocaml",
    "htm"        -> "html",
    "html"       -> "html",
    "tex"        -> "latex",
    "bat"        -> "bat",
    "cmd"        -> "bat",
    "tf"         -> "terraform",
    "tfvars"     -> "terraform",
    "gql"        -> "graphql",
    "graphql"    -> "graphql",
    "gradle"     -> "groovy",
    "dockerfile" -> "dockerfile",
    "txt"        -> "plaintext"
  )

  /** An LSP language id: the index's own language name when it has one, else by filename or
    * extension mapped to standard LSP language ids, restricted to safe identifier characters
    * (no path separators or dots that could traverse editor filetype scripts).
    */
  def languageId(path: String, indexed: Option[String]): String = {
    val raw = indexed.map(_.toLowerCase).filter(_.nonEmpty).getOrElse {
      val fileName  = path.substring(path.lastIndexOf('/') + 1)
      val lowerName = fileName.toLowerCase
      LanguageByFileName
        .get(lowerName)
        .orElse(Option.when(lowerName.startsWith("dockerfile."))("dockerfile"))
        .getOrElse {
          val dot = lowerName.lastIndexOf('.')
          val ext = if dot > 0 then lowerName.substring(dot + 1) else ""
          LanguageByExtension.getOrElse(ext, ext)
        }
    }
    if SafeLanguageId.matches(raw) then raw else "plaintext"
  }
}
