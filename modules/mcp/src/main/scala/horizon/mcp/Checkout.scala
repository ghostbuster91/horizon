package horizon.mcp

import java.nio.file.Path as JPath

import cats.effect.IO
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

      def read(path: String): IO[Option[String]] = {
        val file = workspace.root.resolve(path.stripPrefix("/")).normalize
        if !file.startsWith(workspace.root) then IO.pure(None)
        else {
          val onDisk = Path.fromNioPath(file)
          Files[IO]
            .isRegularFile(onDisk)
            .ifM(Files[IO].readUtf8(onDisk).compile.string.map(Some(_)), IO.pure(None))
        }
      }
    }
}
