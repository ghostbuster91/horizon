package horizon.client

import java.nio.file.Path as JPath

import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Resource}
import org.eclipse.jgit.lib.{Constants, Repository}
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.storage.file.FileRepositoryBuilder

/** What the language server reads from the user's own checkout (ADR 0010): which
  * repository it is (`origin`), where it is (`HEAD`'s first-parent ancestry) and the
  * repository-relative path of an open file. Read with JGit, never `git` itself, and only
  * ever read.
  */
final case class WorkspaceRepo(root: JPath, slug: RepoSlug) {

  /** `file` relative to the work tree, `/`-separated, or `None` outside it. */
  def relativePath(file: JPath): Option[String] = {
    val normalized = file.toAbsolutePath.normalize
    Option
      .when(normalized.startsWith(root))(
        root.relativize(normalized).iterator.asScala.map(_.toString).mkString("/")
      )
      .filter(_.nonEmpty)
  }
}

object WorkspaceRepo {

  /** How far back `nearestSnapshot` looks: with CI indexing every default-branch push, an
    * ancestor this far back is already too stale to be worth answering from.
    */
  val MaxAncestry: Int = 256

  /** The repository containing `dir`, or `None` when it is not a git checkout or its
    * `origin` is not a URL that names an `owner/name`.
    */
  def discover(dir: JPath): IO[Option[WorkspaceRepo]] =
    open(dir)
      .use {
        case None       => IO.pure(None)
        case Some(repo) =>
          IO.blocking {
            if repo.isBare then None
            else {
              val origin = Option(repo.getConfig.getString("remote", "origin", "url"))
              for {
                workTree <- Option(repo.getWorkTree)
                slug     <- origin.flatMap(RemoteUrl.slug)
              } yield WorkspaceRepo(workTree.toPath.toAbsolutePath.normalize, slug)
            }
          }
      }
      .handleError(_ => None)

  /** The commit `HEAD` points at, `None` on an unborn branch. */
  def head(workspace: WorkspaceRepo): IO[Option[String]] =
    open(workspace.root).use {
      case None       => IO.pure(None)
      case Some(repo) => IO.blocking(Option(repo.resolve(Constants.HEAD)).map(_.name))
    }

  /** The commit checked out in the repository containing `dir`. `None` when `dir` is in
    * no git checkout, or its `HEAD` is unborn or unreadable.
    */
  def headAt(dir: JPath): IO[Option[String]] =
    open(dir)
      .use {
        case None       => IO.pure(None)
        case Some(repo) => IO.blocking(Option(repo.resolve(Constants.HEAD)).map(_.name))
      }
      .handleError(_ => None)

  /** `HEAD` and its first parents, newest first, at most [[MaxAncestry]] commits — the
    * order `nearestSnapshot` prefers them in. Empty on an unborn branch.
    */
  def headAncestry(workspace: WorkspaceRepo): IO[List[String]] =
    open(workspace.root).use {
      case None       => IO.pure(Nil)
      case Some(repo) =>
        IO.blocking(Option(repo.resolve(Constants.HEAD))).flatMap {
          case None       => IO.pure(Nil)
          case Some(head) =>
            Resource.fromAutoCloseable(IO.blocking(RevWalk(repo))).use { walk =>
              IO.blocking {
                walk.setFirstParent(true)
                walk.markStart(walk.parseCommit(head))
                walk.iterator.asScala.take(MaxAncestry).map(_.name).toList
              }
            }
        }
    }

  private def open(dir: JPath): Resource[IO, Option[Repository]] =
    Resource.make(
      IO.blocking {
        val builder = FileRepositoryBuilder().findGitDir(dir.toFile)
        Option(builder.getGitDir).map(_ => builder.build())
      }
    )(repo => IO.blocking(repo.foreach(_.close())))
}
