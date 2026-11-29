package horizon.git

import java.nio.charset.StandardCharsets.UTF_8

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.treewalk.TreeWalk
import weaver.IOSuite

/** Mirrors a real repository and reads it back.
  *
  * The upstream repository is built here with JGit and fetched over a `file://` URL, so
  * there is no network, no container and no committed fixture — and the mirroring itself
  * is what is under test rather than a stand-in for it. That matters more than usual,
  * because this is the component spec §7 calls the one stateful piece: if it silently
  * mirrors nothing, every snapshot ingests with no contents.
  *
  * Every directory these tests make is a `Resource`, so a run leaves nothing behind in the
  * temporary filesystem — which the first version of this suite did, twelve at a time.
  */
object GitMirrorsSuite extends IOSuite {

  override type Res = Mirrored

  override def sharedResource: Resource[IO, Mirrored] =
    for {
      upstream   <- Upstream.create
      mirrorRoot <- Upstream.tempRoot
      mirrors    <- Resource.eval(GitMirrors.instance(mirrorRoot))
    } yield Mirrored(upstream, mirrors)

  test("a commit's files are readable from the mirror") { mirrored =>
    val (upstream, mirrors) = (mirrored.upstream, mirrored.mirrors)
    mirrors.open(upstream.repo, upstream.firstCommit).use { snapshot =>
      for {
        readme <- snapshot.contents("README.md")
        source <- snapshot.contents("src/A.java")
        blob   <- snapshot.blob("src/A.java")
        absent <- snapshot.contents("src/Nowhere.java")
      } yield expect.all(
        readme.flatMap(_.decodeUtf8.toOption) == Some("first\n"),
        source.flatMap(_.decodeUtf8.toOption) == Some("class A {}\n"),
        blob.map(_.lineCount) == Some(1),
        blob.exists(_.sha.length == 40),
        absent.isEmpty
      )
    }
  }

  test("the blob sha is git's own, so a mismatch can be noticed later (spec §4)") { mirrored =>
    // Not a digest of our own devising: it has to be the id `git cat-file` would print, or
    // comparing it against what an index claims proves nothing.
    val (upstream, mirrors) = (mirrored.upstream, mirrored.mirrors)
    for {
      expected <- upstream.blobShaOf("README.md", upstream.firstCommit)
      found    <- mirrors.open(upstream.repo, upstream.firstCommit).use(_.blob("README.md"))
    } yield expect.same(Some(expected), found.map(_.sha))
  }

  test("line counts are what a reader would count") { mirrored =>
    val (upstream, mirrors) = (mirrored.upstream, mirrored.mirrors)
    mirrors.open(upstream.repo, upstream.secondCommit).use { snapshot =>
      for {
        terminated   <- snapshot.blob("counts/three-lines.txt")
        unterminated <- snapshot.blob("counts/no-trailing-newline.txt")
        empty        <- snapshot.blob("counts/empty.txt")
      } yield expect.all(
        terminated.map(_.lineCount) == Some(3),
        // A file whose last line has no newline still has that line.
        unterminated.map(_.lineCount) == Some(2),
        empty.map(_.lineCount) == Some(0)
      )
    }
  }

  test("a commit the mirror has never seen is fetched, not failed") { mirrored =>
    // CI uploads as soon as it has built, so the commit an index names is routinely newer
    // than the last time anything fetched this repository. Opening it must fetch rather
    // than report the commit missing.
    val upstream = mirrored.upstream
    freshMirrors.use { onDisk =>
      for {
        first <- onDisk.open(upstream.repo, upstream.firstCommit).use(_.blob("README.md"))
        later <- upstream.commitFile("late.txt", "added after the first mirror\n")
        found <- onDisk.open(upstream.repo, later).use(_.contents("late.txt"))
      } yield expect.all(
        first.isDefined,
        found.flatMap(_.decodeUtf8.toOption) == Some("added after the first mirror\n")
      )
    }
  }

  test("a commit that does not exist fails the job, by name") { mirrored =>
    // Spec §4 asserts the commit before writing anything: an index whose source we cannot
    // read is useless, and a snapshot with no contents is worse than a refused upload.
    val (upstream, mirrors) = (mirrored.upstream, mirrored.mirrors)
    val missing             = "0" * 40
    mirrors
      .open(upstream.repo, missing)
      .use(_ => IO.unit)
      .attempt
      .map { outcome =>
        expect.same(
          Left(GitException(GitError.CommitNotFound(upstream.repo.slug, missing))),
          outcome
        )
      }
  }

  test("a repository that cannot be fetched is named too") { mirrored =>
    val upstream = mirrored.upstream
    Upstream.tempRoot
      .use { root =>
        val gone = MirrorRepo("acme", "gone", s"file://${root / "nothing-here.git"}")
        GitMirrors.instance(root).flatMap(_.open(gone, upstream.firstCommit).use(_ => IO.unit))
      }
      .attempt
      .map {
        case Left(GitException(GitError.MirrorUnavailable(slug, _))) =>
          expect.same("acme/gone", slug)
        case other => failure(s"expected MirrorUnavailable, got $other")
      }
  }

  test("the mirror is bare, and lands where its slug says") { mirrored =>
    // Nothing here ever checks anything out, and a working tree would be a copy of every
    // file in the estate for no purpose (spec §3).
    val upstream = mirrored.upstream
    Upstream.tempRoot.use { root =>
      for {
        mirrors  <- GitMirrors.instance(root)
        _        <- mirrors.open(upstream.repo, upstream.firstCommit).use(_ => IO.unit)
        directory = root / "acme" / "widgets.git"
        isBare   <- Files[IO].isDirectory(directory)
        head     <- Files[IO].exists(directory / "HEAD")
        nested   <- Files[IO].exists(directory / ".git")
        checkout <- Files[IO].exists(directory / "README.md")
      } yield expect.all(isBare, head, !nested, !checkout)
    }
  }

  test("two jobs for one repository do not fight over git's lock file") { mirrored =>
    // What weaver found by running this suite's tests concurrently: a clone or fetch takes
    // git's own `config.lock`, so without serializing per repository one of two
    // simultaneous jobs fails on a lock file instead of waiting. A push and a release tag
    // landing together is the ordinary case, not an exotic one.
    val upstream = mirrored.upstream
    freshMirrors.use { onDisk =>
      List
        .fill(8)(upstream.firstCommit)
        .parTraverse(sha => onDisk.open(upstream.repo, sha).use(_.blob("README.md")))
        .map(blobs => expect(blobs.forall(_.isDefined)))
    }
  }

  test("a path that is a directory is not a file") { mirrored =>
    val (upstream, mirrors) = (mirrored.upstream, mirrored.mirrors)
    mirrors
      .open(upstream.repo, upstream.firstCommit)
      .use(_.blob("src"))
      .attempt
      .map {
        case Left(GitException(GitError.NotABlob(_, path))) => expect.same("src", path)
        case other                                          => failure(s"expected NotABlob, got $other")
      }
  }

  test("a symlink is read as the file it points at, and only inside the repository") { mirrored =>
    // sbt's own build symlinks Scala sources between projects, and scip-java emits a
    // document for each link — failing the path failed the whole snapshot.
    val (upstream, mirrors) = (mirrored.upstream, mirrored.mirrors)
    for {
      sha <- upstream.commitSymlinks(
               List(
                 "links/A.java"   -> "../src/A.java",
                 "links/Chained"  -> "A.java",
                 "links/outside"  -> "../../outside.txt",
                 "links/absolute" -> "/etc/hostname",
                 "links/loop-a"   -> "loop-b",
                 "links/loop-b"   -> "loop-a",
                 "links/dangling" -> "../src/Nowhere.java"
               )
             )
      targetSha <- upstream.blobShaOf("src/A.java", sha)
      read      <- mirrors.open(upstream.repo, sha).use { snapshot =>
                (
                  snapshot.contents("links/A.java"),
                  snapshot.contents("links/Chained"),
                  snapshot.blob("links/A.java"),
                  List("links/outside", "links/absolute", "links/loop-a", "links/dangling")
                    .traverse(snapshot.contents)
                ).tupled
              }
      (direct, chained, blob, unreadable) = read
    } yield expect.all(
      direct.flatMap(_.decodeUtf8.toOption) == Some("class A {}\n"),
      chained == direct,
      blob.map(_.sha) == Some(targetSha),
      unreadable.forall(_.isEmpty)
    )
  }

  test("an already-mirrored commit is served locally without touching upstream") { mirrored =>
    val upstream = mirrored.upstream
    freshMirrors.use { onDisk =>
      val deadRemote =
        upstream.repo.copy(cloneUrl = "file:///nonexistent/should-not-be-fetched.git")
      for {
        _     <- onDisk.open(upstream.repo, upstream.firstCommit).use(_.blob("README.md"))
        local <- onDisk.open(deadRemote, upstream.firstCommit).use(_.contents("README.md"))
      } yield expect.same(Some("first\n"), local.flatMap(_.decodeUtf8.toOption))
    }
  }

  test("a failed initial clone does not leave behind a wedged mirror directory") { mirrored =>
    val upstream = mirrored.upstream
    freshMirrors.use { onDisk =>
      val badRemote = upstream.repo.copy(cloneUrl = "file:///nonexistent/broken-clone.git")
      for {
        failed    <- onDisk.open(badRemote, upstream.firstCommit).use(_ => IO.unit).attempt
        recovered <- onDisk.open(upstream.repo, upstream.firstCommit).use(_.contents("README.md"))
      } yield expect(failed.isLeft) and
        expect.same(Some("first\n"), recovered.flatMap(_.decodeUtf8.toOption))
    }
  }

  /** Mirrors over a directory of their own, deleted with the resource. */
  private def freshMirrors: Resource[IO, GitMirrors[IO]] =
    Upstream.tempRoot.evalMap(GitMirrors.instance)

}

/** One upstream repository and the mirrors of it this suite shares. */
final case class Mirrored(upstream: Upstream, mirrors: GitMirrors[IO])

/** A real repository on disk, plus the commits these tests refer to. */
final class Upstream(val directory: Path, val firstCommit: String, val secondCommit: String) {

  def repo: MirrorRepo = MirrorRepo("acme", "widgets", s"file://$directory")

  /** Adds a commit upstream, after the mirror already exists. */
  def commitFile(path: String, contents: String): IO[String] =
    IO.blocking {
      val git = Git.open(directory.toNioPath.toFile)
      try {
        Upstream.write(directory, path, contents)
        val _ = git.add().addFilepattern(path).call()
        git.commit().setMessage(s"add $path").setSign(false).call().getName
      } finally git.close()
    }

  /** Commits symlinks upstream, each `path -> target` exactly as `ln -s target path`. */
  def commitSymlinks(links: List[(String, String)]): IO[String] =
    IO.blocking {
      val git = Git.open(directory.toNioPath.toFile)
      try {
        links.foreach { (path, target) =>
          val link = directory.toNioPath.resolve(path)
          val _    = java.nio.file.Files.createDirectories(link.getParent)
          val _    = java.nio.file.Files.createSymbolicLink(link, java.nio.file.Path.of(target))
          val _    = git.add().addFilepattern(path).call()
        }
        git.commit().setMessage("add symlinks").setSign(false).call().getName
      } finally git.close()
    }

  /** The blob id git itself records for a path, to compare against what the mirror says. */
  def blobShaOf(path: String, commitSha: String): IO[String] =
    IO.blocking {
      val git = Git.open(directory.toNioPath.toFile)
      try {
        val repository = git.getRepository
        val tree       = repository.resolve(s"$commitSha^{tree}")
        val walk       = TreeWalk.forPath(repository, path, tree)
        try walk.getObjectId(0).name
        finally walk.close()
      } finally git.close()
    }
}

object Upstream {

  /** A temporary directory that is really gone afterwards.
    *
    * Not `Files[IO].tempDirectory`: its release does not remove a directory with anything
    * in it, and a mirror root always has something in it — a run of this suite left four
    * of them behind before this existed.
    */
  def tempRoot: Resource[IO, Path] =
    Resource.make(Files[IO].createTempDirectory)(root =>
      Files[IO].deleteRecursively(root).attempt.void
    )

  def create: Resource[IO, Upstream] =
    Upstream.tempRoot.evalMap(directory => IO.blocking(build(directory)))

  private def build(directory: Path): Upstream = {
    val git = Git.init().setDirectory(directory.toNioPath.toFile).call()
    try {
      write(directory, "README.md", "first\n")
      write(directory, "src/A.java", "class A {}\n")
      val _     = git.add().addFilepattern(".").call()
      val first = git.commit().setMessage("first").setSign(false).call().getName

      write(directory, "counts/three-lines.txt", "one\ntwo\nthree\n")
      write(directory, "counts/no-trailing-newline.txt", "one\ntwo")
      write(directory, "counts/empty.txt", "")
      val _      = git.add().addFilepattern(".").call()
      val second = git.commit().setMessage("counts").setSign(false).call().getName

      Upstream(directory, first, second)
    } finally git.close()
  }

  /** Blocking and `java.nio`, deliberately: this runs inside the one `IO.blocking` that
    * also drives JGit, and routing the writes through fs2 would split one setup step into
    * two descriptions of itself.
    */
  private[git] def write(root: Path, path: String, contents: String): Unit = {
    val file = root.toNioPath.resolve(path)
    val _    = java.nio.file.Files.createDirectories(file.getParent)
    val _    = java.nio.file.Files.write(file, contents.getBytes(UTF_8))
  }
}
