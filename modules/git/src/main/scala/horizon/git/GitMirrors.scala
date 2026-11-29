package horizon.git

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

import scala.annotation.tailrec

import cats.effect.std.Mutex
import cats.effect.{IO, Ref, Resource}
import fs2.io.file.{Files, Path}
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.errors.GitAPIException
import org.eclipse.jgit.errors.{
  IncorrectObjectTypeException,
  MissingObjectException,
  RevisionSyntaxException
}
import org.eclipse.jgit.lib.{FileMode, ObjectId, Repository}
import org.eclipse.jgit.revwalk.{RevTree, RevWalk}
import org.eclipse.jgit.transport.{RefSpec, UsernamePasswordCredentialsProvider}
import org.eclipse.jgit.treewalk.TreeWalk
import scodec.bits.ByteVector

/** HTTP(S) credentials for cloning/fetching private GHE repositories (e.g. a GHE bot
  * personal access token or GitHub App installation token with `username = "x-access-token"`).
  */
final case class GitCredentials(username: String, token: String) {
  override def toString: String = s"GitCredentials($username, <redacted>)"
}

/** The repository a mirror is of.
  *
  * `org` and `name` decide where it lives on disk, so that a mirror can be found again
  * without consulting the database, and `cloneUrl` is what it is fetched from — the same
  * triple GHE gives us and spec §3's `repo` row stores.
  */
final case class MirrorRepo(org: String, name: String, cloneUrl: String) {

  /** `acme/widgets` — for error messages and for the on-disk path. */
  def slug: String = s"$org/$name"
}

/** Bare git mirrors on local disk, read with JGit (spec §3).
  *
  * This is **the only stateful non-Postgres component** of the system, and spec §7 names
  * it as a risk for that reason: lose the volume and the symbol graph survives in Postgres
  * while file contents do not, until every repository is cloned again.
  *
  * JGit rather than a `git` subprocess: pure JVM, no process management, and it reads a
  * blob at an arbitrary commit directly without a working tree. Mirrors are bare for the
  * same reason — nothing here ever checks anything out, and a working tree would be a copy
  * of every file in the estate for no purpose.
  */
trait GitMirrors[F[_]] {

  /** Fetches the repository's mirror and opens one commit of it.
    *
    * Fetching first, then asserting: spec §4 requires that an index for a commit we cannot
    * read fails the job rather than producing a snapshot with no contents. The commit may
    * legitimately be one we have not seen — CI uploads as soon as it has built — so a miss
    * triggers a fetch before it becomes [[GitError.CommitNotFound]].
    */
  def open(repo: MirrorRepo, commitSha: String): Resource[F, GitSnapshot[F]]
}

object GitMirrors {

  /** Mirrors under `root`, one directory per repository.
    *
    * `instance` because this is the implementation you construct at startup; `root` is a
    * volume whose sizing and backup have an owner (spec §7).
    *
    * In `IO` because of the lock table. A clone or fetch takes git's own `config.lock`, so
    * two jobs for the same repository at the same time make one of them fail on a lock
    * file rather than wait — and two jobs for one repository is the ordinary case, not an
    * exotic one: a push and a release tag land together, and the queue does not promise
    * otherwise. Fetches are therefore serialized per repository.
    *
    * Per *process*. Two workers sharing a volume would still collide, which surfaces as
    * [[GitError.MirrorUnavailable]] for the loser to retry; making it correct across
    * processes needs a lock the filesystem can see, and that is worth building when there
    * is a second worker to test it against.
    */
  def instance(root: Path): IO[GitMirrors[IO]] =
    instance(root, None)

  def instance(root: Path, credentials: Option[GitCredentials]): IO[GitMirrors[IO]] =
    Ref.of[IO, Map[String, Mutex[IO]]](Map.empty).map(locks => withLocks(root, credentials, locks))

  private def withLocks(
      root: Path,
      credentials: Option[GitCredentials],
      locks: Ref[IO, Map[String, Mutex[IO]]]
  ): GitMirrors[IO] = {
    val credentialsProvider =
      credentials.map(creds => UsernamePasswordCredentialsProvider(creds.username, creds.token))
    new GitMirrors[IO] {

      override def open(repo: MirrorRepo, commitSha: String): Resource[IO, GitSnapshot[IO]] =
        Resource.eval(validate(repo)).flatMap { _ =>
          val directory = mirrorDirectory(repo)
          Resource.eval(tryOpenLocal(directory, commitSha)).flatMap {
            case Some((git, commit)) =>
              Resource
                .make(IO.pure(git))(open => IO.blocking(open.close()))
                .evalMap(open => snapshotOf(repo, open.getRepository, commit))
            case None =>
              for {
                synced <- Resource.eval(mirror(repo))
                git    <-
                  Resource.make(
                    IO.blocking(Git.open(synced.toNioPath.toFile)).adaptError(unavailable(repo))
                  )(open => IO.blocking(open.close()))
                commit   <- Resource.eval(resolve(repo, git.getRepository, commitSha))
                snapshot <- Resource.eval(snapshotOf(repo, git.getRepository, commit))
              } yield snapshot
          }
        }

      /** `org`/`name` end up as path components under `root` (and as a fetch URL
        * rewrite); rejecting anything that is not a plain single segment is what keeps a
        * repository named e.g. `../../etc` from escaping it.
        */
      private def validate(repo: MirrorRepo): IO[Unit] =
        if (isPathSafe(repo.org) && isPathSafe(repo.name)) IO.unit
        else IO.raiseError(GitException(GitError.InvalidRepoSlug(repo.slug)))

      private def isPathSafe(component: String): Boolean =
        component.nonEmpty &&
          component != "." && component != ".." &&
          !component.contains('/') && !component.contains('\\') && !component.contains('\u0000')

      private def mirrorDirectory(repo: MirrorRepo): Path =
        root / repo.org / s"${repo.name}.git"

      private def isValidMirror(directory: Path): IO[Boolean] =
        Files[IO].isRegularFile(directory / "HEAD")

      /** Fast path for already-mirrored commits (the common case on API reads): avoids
        * taking the per-repo fetch lock and avoids hitting upstream over the network when
        * the commit object is already on disk.
        */
      private def tryOpenLocal(
          directory: Path,
          commitSha: String
      ): IO[Option[(Git, ObjectId)]] =
        isValidMirror(directory).flatMap {
          case false => IO.pure(None)
          case true  =>
            IO.blocking(Git.open(directory.toNioPath.toFile)).attempt.flatMap {
              case Left(_)    => IO.pure(None)
              case Right(git) =>
                resolveOption(git.getRepository, commitSha).flatMap {
                  case Some(commit) => IO.pure(Some((git, commit)))
                  case None         => IO.blocking(git.close()).as(None)
                }
            }
        }

      /** Clones on first sight, fetches afterwards.
        *
        * `--mirror` semantics in both cases: every ref, including tags, because spec §3
        * indexes release tags and not only branch heads, and a tag we did not fetch is a
        * release nobody can navigate into.
        *
        * Initial clones go to a sibling staging directory and move atomically into place so
        * a failed or interrupted clone never leaves behind a half-written directory that
        * would wedge subsequent opens.
        */
      private def mirror(repo: MirrorRepo): IO[Path] = {
        val directory = mirrorDirectory(repo)

        val clone =
          for {
            _      <- Files[IO].createDirectories(root / repo.org)
            token  <- IO(UUID.randomUUID().toString)
            staging = root / repo.org / s".${repo.name}.git.tmp-$token"
            _      <- IO
                   .blocking {
                     val command = Git
                       .cloneRepository()
                       .setURI(repo.cloneUrl)
                       .setDirectory(staging.toNioPath.toFile)
                       .setBare(true)
                       .setMirror(true)
                     credentialsProvider.foreach { provider =>
                       val _ = command.setCredentialsProvider(provider)
                     }
                     command.call().close()
                   }
                   .adaptError(unavailable(repo))
                   .onError(_ => Files[IO].deleteRecursively(staging).attempt.void)
            _ <- Files[IO].exists(directory).ifM(Files[IO].deleteRecursively(directory), IO.unit)
            _ <- Files[IO]
                   .move(staging, directory)
                   .onError(_ => Files[IO].deleteRecursively(staging).attempt.void)
          } yield ()

        val fetch = IO
          .blocking {
            val git = Git.open(directory.toNioPath.toFile)
            try {
              // A repo renamed/moved on GHE keeps its row (and its mirror directory) but
              // gets a new clone_url; without this the mirror would keep fetching from
              // wherever it was first cloned, forever.
              val config     = git.getRepository.getConfig
              val currentUrl = Option(config.getString("remote", "origin", "url"))
              if (!currentUrl.contains(repo.cloneUrl)) {
                config.setString("remote", "origin", "url", repo.cloneUrl)
                config.save()
              }
              val command = git
                .fetch()
                .setRemote("origin")
                .setRefSpecs(RefSpec("+refs/*:refs/*"))
                .setRemoveDeletedRefs(true)
              credentialsProvider.foreach { provider =>
                val _ = command.setCredentialsProvider(provider)
              }
              val _ = command.call()
            } finally git.close()
          }
          .adaptError(unavailable(repo))

        val mirrored = isValidMirror(directory).ifM(fetch, clone)

        lockFor(repo.slug).flatMap(_.lock.surround(mirrored)).as(directory)
      }

      /** One mutex per repository, created on first sight.
        *
        * The mutex allocated before the `modify` is discarded when another fiber got there
        * first. That is the cost of producing an effect's result outside the atomic update,
        * and it is a few bytes, once, per repository.
        */
      private def lockFor(slug: String): IO[Mutex[IO]] =
        for {
          fresh <- Mutex[IO]
          mutex <- locks.modify { existing =>
                     existing.get(slug) match {
                       case Some(found) => (existing, found)
                       case None        => (existing.updated(slug, fresh), fresh)
                     }
                   }
        } yield mutex

      /** `^{commit}` so that a tag resolves to what it points at, and an annotated tag's
        * own object is never mistaken for a commit.
        */
      private def resolveOption(repository: Repository, sha: String): IO[Option[ObjectId]] =
        IO.blocking(Option(repository.resolve(s"$sha^{commit}")))
          // `resolve` returns null for a ref it cannot find but *throws* for an object id
          // that is not in the repository, and again for a revision it cannot even parse.
          // All three mean one thing to a caller: this commit is not here.
          .recover {
            case _: MissingObjectException       => None
            case _: IncorrectObjectTypeException => None
            case _: RevisionSyntaxException      => None
          }

      private def resolve(repo: MirrorRepo, repository: Repository, sha: String): IO[ObjectId] =
        resolveOption(repository, sha).flatMap {
          case Some(commit) => IO.pure(commit)
          case None         => IO.raiseError(GitException(GitError.CommitNotFound(repo.slug, sha)))
        }

      /** The two ways mirroring fails for reasons outside this process: git said no, or
        * the filesystem or network did. Anything else is a bug here and should not be
        * dressed up as a transport problem.
        */
      private def unavailable(repo: MirrorRepo): PartialFunction[Throwable, Throwable] = {
        case failure: GitAPIException =>
          GitException(GitError.MirrorUnavailable(repo.slug, describe(failure)))
        case failure: IOException =>
          GitException(GitError.MirrorUnavailable(repo.slug, describe(failure)))
      }
    }
  }

  /** Resolves the commit's tree once per opened snapshot rather than once per file
    * lookup: a document resolver reads many paths out of the same commit, and re-walking
    * from the commit object every time was pure repeated work for a value that cannot
    * change once the snapshot is open.
    */
  private def snapshotOf(
      repo: MirrorRepo,
      repository: Repository,
      commit: ObjectId
  ): IO[GitSnapshot[IO]] =
    resolveTree(repository, commit).map { tree =>
      new GitSnapshot[IO] {

        override def blob(path: String): IO[Option[GitBlob]] =
          load(path).map(_.map((id, bytes) => GitBlob(id.name, lineCount(bytes))))

        override def contents(path: String): IO[Option[ByteVector]] =
          load(path).map(_.map((_, bytes) => bytes))

        /** One tree walk serves both questions: the blob id and the bytes come out of the
          * same lookup, and asking twice would read the object twice for a file that is
          * about to be read anyway.
          */
        private def load(path: String): IO[Option[(ObjectId, ByteVector)]] =
          IO.blocking(follow(path, MaxSymlinkHops))

        /** A symlink is followed to the file it names, because that file is what the
          * compiler read when it indexed the link's path — sbt's own build symlinks Scala
          * sources between projects, and scip-java emits a document for each link. The
          * blob id is the target's, for the same reason.
          *
          * A link that leaves the repository, or that does not settle within
          * [[MaxSymlinkHops]], names nothing the mirror can serve, which is the same answer
          * as a path that is not in the commit at all.
          */
        @tailrec
        private def follow(path: String, hopsLeft: Int): Option[(ObjectId, ByteVector)] =
          entryAt(path) match {
            case None => None
            case Some((mode, id))
                if mode == FileMode.REGULAR_FILE ||
                  mode == FileMode.EXECUTABLE_FILE =>
              Some((id, bytesOf(id)))
            case Some((mode, id)) if mode == FileMode.SYMLINK =>
              SymlinkTarget.resolve(path, String(bytesOf(id).toArray, UTF_8)) match {
                case Some(target) if hopsLeft > 0 => follow(target, hopsLeft - 1)
                case _                            => None
              }
            case Some(_) => throw GitException(GitError.NotABlob(repo.slug, path))
          }

        private def entryAt(path: String): Option[(FileMode, ObjectId)] =
          Option(TreeWalk.forPath(repository, path, tree)).map { entry =>
            try (entry.getFileMode(0), entry.getObjectId(0))
            finally entry.close()
          }

        private def bytesOf(id: ObjectId): ByteVector =
          ByteVector.view(repository.open(id).getBytes)
      }
    }

  /** Enough for any chain a build would make on purpose, and a bound on a link cycle. */
  private val MaxSymlinkHops: Int = 8

  private def resolveTree(repository: Repository, commit: ObjectId): IO[RevTree] =
    IO.blocking {
      val walk = RevWalk(repository)
      try walk.parseCommit(commit).getTree
      finally walk.close()
    }

  /** Lines as a reader counts them: newline-terminated lines, plus a final one if the file
    * does not end in a newline. An empty file has no lines.
    */
  private def lineCount(bytes: ByteVector): Int = {
    val newlines = bytes.foldLeft(0)((count, byte) => if (byte == '\n') count + 1 else count)
    if (bytes.isEmpty) 0
    else if (bytes.last == '\n') newlines
    else newlines + 1
  }

  private def describe(failure: Throwable): String =
    Option(failure.getMessage).getOrElse(failure.getClass.getName)
}
