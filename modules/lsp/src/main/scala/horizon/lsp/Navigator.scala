package horizon.lsp

import java.net.URI
import java.nio.file.{Path as JPath, Paths}

import cats.effect.{IO, Ref}
import cats.syntax.all.*

import horizon.client.{LineMap, WorkspaceRepo}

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
        api
          .tree(dir.repo, dir.commitSha, dir.path)
          .map(_.map { entries =>
            entries
              .filter(_.path.nonEmpty)
              .map(Navigator.entryOf(dir, _))
              .sortBy(entry => (!entry.isDirectory, entry.name))
          })
    }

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
        api.documentText(doc).flatTap { fetched =>
          // A snapshot is immutable, so an entry never goes stale; the bound only caps memory.
          texts.update(m =>
            (if m.size >= Navigator.MaxCachedTexts then Map.empty else m).updated(doc, fetched)
          )
        }
    }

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

  /** An LSP language id: the index's own language name when it has one, else by extension,
    * restricted to safe identifier characters (no path separators or dots that could
    * traverse editor filetype scripts).
    */
  def languageId(path: String, indexed: Option[String]): String = {
    val raw = indexed.map(_.toLowerCase).filter(_.nonEmpty).getOrElse {
      val fileName = path.substring(path.lastIndexOf('/') + 1)
      val dot      = fileName.lastIndexOf('.')
      val ext      = if dot > 0 then fileName.substring(dot + 1).toLowerCase else ""
      ext match {
        case "scala" | "sbt" | "sc" => "scala"
        case "java"                 => "java"
        case "kt" | "kts"           => "kotlin"
        case other                  => other
      }
    }
    if SafeLanguageId.matches(raw) then raw else "plaintext"
  }
}
