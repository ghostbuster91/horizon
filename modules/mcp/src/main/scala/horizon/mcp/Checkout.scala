package horizon.mcp

import java.nio.file.{InvalidPathException, Path as JPath}

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}

import horizon.client.{RepoSlug, WorkspaceRepo}

/** The agent's own checkout (ADR 0011): the git repository `horizon mcp` was started in.
  * A call about that repository with no `revision` is answered from the newest indexed
  * ancestor of its `HEAD`, with lines translated between the file on disk and the indexed
  * one, as the editor's are (ADR 0010). Only ever read.
  */
trait Checkout[F[_]] {

  /** The repository its `origin` names. */
  def repository: RepoSlug

  /** `HEAD` and its first parents, newest first: the order to prefer snapshots in. */
  def ancestry: F[List[String]]

  /** The file at `path` from the work tree's root, as it is on disk now; `None` when there
    * is none, or `path` leaves the work tree.
    */
  def read(path: String): F[Option[String]]
}

object Checkout {

  /** The checkout containing `dir`, or `None` outside one or with no usable `origin`. */
  def discover(dir: JPath): IO[Option[Checkout[IO]]] =
    WorkspaceRepo.discover(dir).map(_.map(instance))

  private def instance(workspace: WorkspaceRepo): Checkout[IO] =
    new Checkout[IO] {
      val repository: RepoSlug = workspace.slug

      def ancestry: IO[List[String]] = WorkspaceRepo.headAncestry(workspace)

      def read(path: String): IO[Option[String]] =
        Either.catchOnly[InvalidPathException](
          workspace.root.resolve(path.stripPrefix("/")).normalize
        ) match {
          case Left(_)                                         => IO.pure(None)
          case Right(file) if !file.startsWith(workspace.root) => IO.pure(None)
          case Right(file)                                     =>
            val rootPath      = Path.fromNioPath(workspace.root)
            val candidatePath = Path.fromNioPath(file)
            (Files[IO].realPath(rootPath), Files[IO].realPath(candidatePath))
              .flatMapN { (realRoot, realFile) =>
                val inGit = realRoot.relativize(realFile).names.exists(_.toString == ".git")
                if !realFile.startsWith(realRoot) || inGit then IO.pure(None)
                else
                  Files[IO]
                    .isRegularFile(realFile)
                    .ifM(
                      Files[IO].readUtf8(realFile).compile.string.map(Some(_)),
                      IO.pure(None)
                    )
              }
              .handleError(_ => None)
        }
    }
}
