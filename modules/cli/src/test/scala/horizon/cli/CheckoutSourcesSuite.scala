package horizon.cli

import java.io.ByteArrayInputStream

import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.dircache.{DirCache, DirCacheEntry}
import org.eclipse.jgit.lib.{
  CommitBuilder,
  Constants,
  FileMode,
  ObjectId,
  PersonIdent,
  TreeFormatter
}
import org.scip_code.scip as wire
import weaver.SimpleIOSuite

import horizon.scip.index.{FillSummary, ScipMetadata, SourceLookup, ToolInfo, UnindexedFile}

/** ADR 0014: the checkout as the source of `Document.text`, and the confinement that keeps
  * an index from making `horizon upload` ship files from outside the repository.
  */
object CheckoutSourcesSuite extends SimpleIOSuite {

  test("a file under the project root is read") {
    checkout.use { case (repo, _) =>
      lookup(repo, repo, "src/A.java").map(found =>
        expect.same(SourceLookup.Found("class A {}\n"), found)
      )
    }
  }

  test("a file that is not there is missing, not an error") {
    checkout.use { case (repo, _) =>
      lookup(repo, repo, "src/Gone.java").map(found => expect.same(SourceLookup.Missing, found))
    }
  }

  test("dot-dot out of the source root is refused, even when the target exists or does not") {
    checkout.use { case (repo, outside) =>
      for {
        existing <- lookup(repo, repo, s"../${outside.fileName}/secret.txt")
        missing  <- lookup(repo, repo, s"../${outside.fileName}/does-not-exist.txt")
      } yield refused(existing) and refused(missing)
    }
  }

  test("files inside .git (direct or via symlink) are refused") {
    checkout.use { case (repo, _) =>
      for {
        _      <- Files[IO].createDirectories(repo / ".git")
        _      <- write(repo / ".git" / "config", "[http]\n\textraheader = AUTHORIZATION: basic xxx\n")
        _      <- Files[IO].createSymbolicLink(repo / "src" / "GitConfig.java", repo / ".git" / "config")
        direct <- lookup(repo, repo, ".git/config")
        link   <- lookup(repo, repo, "src/GitConfig.java")
      } yield refused(direct) and refused(link)
    }
  }

  test("an invalid path (e.g. containing NUL) is refused rather than crashing") {
    checkout.use { case (repo, _) =>
      lookup(repo, repo, "src/A\u0000.java").map(refused)
    }
  }

  test("a source root that is a regular file fails the upload") {
    checkout.use { case (repo, _) =>
      CheckoutSources.instance(repo / "src" / "A.java", noCommit).attempt.map {
        case Left(CliException(message)) => expect(message.contains("not a directory"))
        case other                       => failure(s"expected a CliException, got $other")
      }
    }
  }

  test("an absolute relative_path is refused") {
    checkout.use { case (repo, outside) =>
      lookup(repo, repo, (outside / "secret.txt").toString).map(refused)
    }
  }

  test("a symlink leaving the source root is refused") {
    checkout.use { case (repo, outside) =>
      Files[IO].createSymbolicLink(repo / "src" / "Leak.java", outside / "secret.txt") >>
        lookup(repo, repo, "src/Leak.java").map(refused)
    }
  }

  test("a symlink inside the source root is followed") {
    checkout.use { case (repo, _) =>
      Files[IO].createSymbolicLink(repo / "src" / "Alias.java", repo / "src" / "A.java") >>
        lookup(repo, repo, "src/Alias.java")
          .map(found => expect.same(SourceLookup.Found("class A {}\n"), found))
    }
  }

  test("a project root outside the source root reads nothing") {
    checkout.use { case (repo, outside) =>
      lookup(repo, outside, "secret.txt").map(refused)
    }
  }

  test("a project root that is not on this machine falls back to the source root") {
    // The index was built in a container that mounted the checkout at /src.
    checkout.use { case (repo, _) =>
      CheckoutSources
        .instance(repo, noCommit)
        .flatMap(_(metadata("file:///no/such/container/mount/")))
        .flatMap(_.read("src/A.java"))
        .map(found => expect.same(SourceLookup.Found("class A {}\n"), found))
    }
  }

  test("a project root that is not a file URI refuses everything") {
    checkout.use { case (repo, _) =>
      CheckoutSources
        .instance(repo, noCommit)
        .flatMap(_(metadata("https://example.com/repo/")))
        .flatMap(_.read("src/A.java"))
        .map(refused)
    }
  }

  test("directory sources resolve directly under sourceRoot regardless of project_root") {
    checkout.use { case (repo, outside) =>
      for {
        sources <- CheckoutSources.directory(repo)
        // Even when Metadata.project_root points at another existing directory (such as
        // scip-java's own working or temporary directory) or is not a file:// URI.
        fromSibling <- sources(metadata(outside.toNioPath.toUri.toString))
        fromNonFile <- sources(metadata("maven:com.acme/lib"))
        foundA      <- fromSibling.read("src/A.java")
        foundB      <- fromNonFile.read("src/A.java")
        escaped     <- fromSibling.read(s"../${outside.fileName}/secret.txt")
      } yield expect.same(SourceLookup.Found("class A {}\n"), foundA) and
        expect.same(SourceLookup.Found("class A {}\n"), foundB) and
        refused(escaped)
    }
  }

  test("malformed UTF-8 is decoded with replacement characters") {
    checkout.use { case (repo, _) =>
      Files[IO]
        .writeAll(repo / "src" / "Latin1.java")(
          fs2.Stream.emits("// caf".getBytes.toSeq :+ 0xe9.toByte :+ '\n'.toByte)
        )
        .compile
        .drain >>
        lookup(repo, repo, "src/Latin1.java")
          .map(found => expect.same(SourceLookup.Found("// caf�\n"), found))
    }
  }

  test("a source root that does not exist fails the upload") {
    CheckoutSources.instance(Path("/no/such/checkout"), noCommit).attempt.map {
      case Left(CliException(message)) => expect(message.contains("--source-root"))
      case other                       => failure(s"expected a CliException, got $other")
    }
  }

  test("the fill writes a temporary index whose documents carry the checkout's text") {
    checkout.use { case (repo, outside) =>
      val index = wire.Index.newBuilder
        .setMetadata(
          wire.Metadata.newBuilder
            .setProjectRoot(repo.toNioPath.toUri.toString)
            .setToolInfo(wire.ToolInfo.newBuilder.setName("scip-java").setVersion("1"))
        )
        .addDocuments(document("src/A.java"))
        .addDocuments(document("src/Gone.java"))
        .addDocuments(document(s"../${outside.fileName}/secret.txt"))
        .build
      Files[IO].tempFile.use { indexFile =>
        for {
          _ <- fs2.Stream
                 .emits(index.toByteArray.toSeq)
                 .through(Files[IO].writeAll(indexFile))
                 .compile
                 .drain
          sources <- CheckoutSources.instance(repo, noCommit)
          result  <- IndexFill.filled(indexFile, sources).use { (filled, summary) =>
                      Files[IO].readAll(filled).compile.to(Array).map(bytes => (bytes, summary))
                    }
        } yield {
          val (bytes, summary) = result
          val texts            = wire.Index
            .parseFrom(ByteArrayInputStream(bytes))
            .getDocumentsList
            .asScala
            .map(d => d.getRelativePath -> d.getText)
            .toMap
          expect.same(1, summary.filled) and
            expect.same(Vector("src/Gone.java"), summary.missing) and
            expect.same(1, summary.refused.size) and
            expect.same("class A {}\n", texts("src/A.java")) and
            expect.same("", texts(s"../${outside.fileName}/secret.txt")) and
            expect(IndexFill.describe(summary).exists(_.contains("missing: src/Gone.java")))
        }
      }
    }
  }

  test("the temporary index is deleted afterwards") {
    checkout.use { case (repo, _) =>
      val index = wire.Index.newBuilder
        .setMetadata(
          wire.Metadata.newBuilder
            .setProjectRoot(repo.toNioPath.toUri.toString)
            .setToolInfo(wire.ToolInfo.newBuilder.setName("scip-java"))
        )
        .build
      Files[IO].tempFile
        .use { indexFile =>
          fs2.Stream
            .emits(index.toByteArray.toSeq)
            .through(Files[IO].writeAll(indexFile))
            .compile
            .drain >>
            CheckoutSources.instance(repo, noCommit).flatMap { sources =>
              IndexFill.filled(indexFile, sources).use((filled, _) => IO.pure(filled))
            }
        }
        .flatMap(Files[IO].exists)
        .map(exists => expect(!exists))
    }
  }

  test("a missing index file is reported as such") {
    checkout.use { case (repo, _) =>
      CheckoutSources.instance(repo, noCommit).flatMap { sources =>
        IndexFill.filled(repo / "no-index.scip", sources).use(_ => IO.unit).attempt.map {
          case Left(CliException(message)) => expect(message.contains("does not exist"))
          case other                       => failure(s"expected a CliException, got $other")
        }
      }
    }
  }

  test("a source file exceeding maxFileBytes is refused without reading it whole") {
    checkout.use { case (repo, _) =>
      for {
        _      <- write(repo / "src" / "Big.java", "x" * 100)
        lookup <- CheckoutSources
                    .instance(repo, noCommit, maxFileBytes = 50)
                    .flatMap(_(metadata(repo.toNioPath.toUri.toString)))
                    .flatMap(_.read("src/Big.java"))
      } yield refused(lookup)
    }
  }

  pureTest("the summary names every file it could not fill") {
    val lines = IndexFill.describe(
      FillSummary(
        2,
        3,
        Vector("a/Gone.java"),
        Vector("../x" -> "resolves outside the source root /r"),
        4,
        Vector("logo.png" -> "binary")
      )
    )
    expect.same(
      List(
        "Source text: 2 filled from the checkout, 3 embedded by the indexer, 1 missing, 1 refused (of 7 documents).",
        "  missing: a/Gone.java",
        "  refused: ../x (resolves outside the source root /r)",
        "Tracked files the index does not name: 4 added, 1 skipped (binary, empty or over the size limit)."
      ),
      lines
    )
  }

  // ADR 0033: the commit's tracked files the index does not name.

  test("the commit's tracked files the index does not name are read from git, not the disk") {
    gitCheckout.use { case (dir, git) =>
      for {
        root   <- Files[IO].realPath(dir)
        commit <- commitFiles(
                    git,
                    List(
                      ("README.md", FileMode.REGULAR_FILE, "# widgets\n".getBytes),
                      ("bin/run.sh", FileMode.EXECUTABLE_FILE, "#!/bin/sh\n".getBytes),
                      ("src/A.java", FileMode.REGULAR_FILE, "class A {}\n".getBytes),
                      ("logo.png", FileMode.REGULAR_FILE, Array[Byte](-119, 80, 78, 71, 0, 1)),
                      (".gitkeep", FileMode.REGULAR_FILE, Array.emptyByteArray),
                      ("data/big.json", FileMode.REGULAR_FILE, ("x" * 100).getBytes),
                      ("link.md", FileMode.SYMLINK, "README.md".getBytes)
                    ),
                    submodule = Some("vendor/lib")
                  )
        // The build changed a tracked file; what goes is the commit's.
        _     <- write(root / "README.md", "# rewritten by the build\n")
        files <-
          TrackedFiles
            .of(root, root, commit, Set("./src/A.java"), maxFileBytes = 50)
            .compile
            .toList
      } yield expect.same(
        Set(
          UnindexedFile.Text("README.md", "# widgets\n"),
          UnindexedFile.Text("bin/run.sh", "#!/bin/sh\n"),
          UnindexedFile.Skipped("logo.png", "binary"),
          UnindexedFile.Skipped(".gitkeep", "empty"),
          UnindexedFile.Skipped("data/big.json", "over the 50-byte limit (100 bytes)")
        ),
        files.toSet
      ) and expect.same(5, files.size)
    }
  }

  test("tracked files skip paths already indexed even with backslashes or redundant segments") {
    gitCheckout.use { case (dir, git) =>
      for {
        root   <- Files[IO].realPath(dir)
        commit <- commitFiles(
                    git,
                    List(
                      ("README.md", FileMode.REGULAR_FILE, "# widgets\n".getBytes),
                      ("src/A.java", FileMode.REGULAR_FILE, "class A {}\n".getBytes),
                      ("src/B.java", FileMode.REGULAR_FILE, "class B {}\n".getBytes)
                    )
                  )
        files <-
          TrackedFiles
            .of(root, root, commit, Set("src\\A.java", "./src//sub/../B.java"))
            .compile
            .toList
      } yield expect.same(List(UnindexedFile.Text("README.md", "# widgets\n")), files)
    }
  }

  test("tracked files are named relative to the project root, and only those under it") {
    gitCheckout.use { case (dir, git) =>
      for {
        root   <- Files[IO].realPath(dir)
        commit <- commitFiles(
                    git,
                    List(
                      ("README.md", FileMode.REGULAR_FILE, "top\n".getBytes),
                      ("module/notes.txt", FileMode.REGULAR_FILE, "notes\n".getBytes)
                    )
                  )
        files <- TrackedFiles.of(root, root / "module", commit, Set.empty).compile.toList
      } yield expect.same(List(UnindexedFile.Text("notes.txt", "notes\n")), files)
    }
  }

  test("outside a git checkout, in a bare repo, or without the commit, nothing is added") {
    checkout.use { case (repo, _) =>
      gitCheckout.use { case (dir, git) =>
        Files[IO].tempDirectory.use { bareDir =>
          for {
            _ <- commitFiles(git, List(("README.md", FileMode.REGULAR_FILE, "x\n".getBytes)))
            _ <- Resource
                   .fromAutoCloseable(
                     IO.blocking(
                       Git.init().setBare(true).setDirectory(bareDir.toNioPath.toFile).call()
                     )
                   )
                   .use_
            root     <- Files[IO].realPath(dir)
            bareRoot <- Files[IO].realPath(bareDir)
            notGit   <- TrackedFiles.of(repo, repo, noCommit, Set.empty).compile.toList
            bare     <- TrackedFiles.of(bareRoot, bareRoot, noCommit, Set.empty).compile.toList
            unknown  <- TrackedFiles.of(root, root, noCommit, Set.empty).compile.toList
          } yield expect(notGit.isEmpty) and expect(bare.isEmpty) and expect(unknown.isEmpty)
        }
      }
    }
  }

  test("the indexed paths git does not track are the generated ones, a link's and a submodule's") {
    gitCheckout.use { case (dir, git) =>
      for {
        root   <- Files[IO].realPath(dir)
        commit <- commitFiles(
                    git,
                    List(
                      ("src/A.java", FileMode.REGULAR_FILE, "class A {}\n".getBytes),
                      ("bin/Run.java", FileMode.EXECUTABLE_FILE, "class Run {}\n".getBytes),
                      ("Link.java", FileMode.SYMLINK, "src/A.java".getBytes)
                    ),
                    submodule = Some("vendor/lib")
                  )
        untracked <- TrackedFiles.untracked(
                       root,
                       root,
                       commit,
                       Set(
                         "./src//A.java",
                         "bin\\Run.java",
                         "target/src_managed/Gen.java",
                         "Link.java",
                         "vendor/lib/B.java"
                       )
                     )
        none <- TrackedFiles.untracked(root, root, commit, Set("src/A.java"))
      } yield expect.same(
        Some(Set("target/src_managed/Gen.java", "Link.java", "vendor/lib/B.java")),
        untracked
      ) and expect.same(Some(Set.empty[String]), none)
    }
  }

  test("the indexed paths are relative to the project root") {
    gitCheckout.use { case (dir, git) =>
      for {
        root   <- Files[IO].realPath(dir)
        commit <- commitFiles(
                    git,
                    List(("module/src/A.java", FileMode.REGULAR_FILE, "class A {}\n".getBytes))
                  )
        untracked <- TrackedFiles.untracked(
                       root,
                       root / "module",
                       commit,
                       Set("src/A.java", "module/src/A.java")
                     )
      } yield expect.same(Some(Set("module/src/A.java")), untracked)
    }
  }

  test("outside a git checkout or without the commit, what is tracked is not known") {
    checkout.use { case (repo, _) =>
      gitCheckout.use { case (dir, git) =>
        for {
          _       <- commitFiles(git, List(("A.java", FileMode.REGULAR_FILE, "x\n".getBytes)))
          root    <- Files[IO].realPath(dir)
          notGit  <- TrackedFiles.untracked(repo, repo, noCommit, Set("A.java"))
          unknown <- TrackedFiles.untracked(root, root, noCommit, Set("A.java"))
          plain   <- CheckoutSources
                     .directory(root)
                     .flatMap(sources =>
                       sources(ScipMetadata(root.toNioPath.toUri.toString, ToolInfo("t", "1")))
                         .flatMap(_.untracked(Set("A.java")))
                     )
        } yield expect.same(None, notGit) and expect.same(None, unknown) and
          expect.same(None, plain)
      }
    }
  }

  test("a blob missing from a partial clone is skipped rather than failing the upload") {
    gitCheckout.use { case (dir, git) =>
      for {
        root   <- Files[IO].realPath(dir)
        commit <- commitFiles(
                    git,
                    List(("README.md", FileMode.REGULAR_FILE, "# widgets\n".getBytes)),
                    missingBlob = Some("sparse/Unfetched.md")
                  )
        files <- TrackedFiles.of(root, root, commit, Set.empty).compile.toList
      } yield expect.same(
        Set(
          UnindexedFile.Text("README.md", "# widgets\n"),
          UnindexedFile.Skipped("sparse/Unfetched.md", "blob not in local clone")
        ),
        files.toSet
      )
    }
  }

  test("the fill appends the commit's other tracked files to the index") {
    gitCheckout.use { case (dir, git) =>
      for {
        root   <- Files[IO].realPath(dir)
        commit <- commitFiles(
                    git,
                    List(
                      ("README.md", FileMode.REGULAR_FILE, "# widgets\n".getBytes),
                      ("src/A.java", FileMode.REGULAR_FILE, "class A {}\n".getBytes)
                    )
                  )
        // Generated by the build: on disk, untracked, and indexed.
        _    <- Files[IO].createDirectories(root / "target" / "src_managed")
        _    <- Files[IO].createDirectories(root / "src")
        _    <- write(root / "src" / "A.java", "class A {}\n")
        _    <- write(root / "target" / "src_managed" / "Gen.java", "class Gen {}\n")
        index = wire.Index.newBuilder
                  .setMetadata(
                    wire.Metadata.newBuilder
                      .setProjectRoot(root.toNioPath.toUri.toString)
                      .setToolInfo(wire.ToolInfo.newBuilder.setName("scip-java"))
                  )
                  .addDocuments(document("src/A.java"))
                  .addDocuments(document("target/src_managed/Gen.java"))
                  .build
        result <- Files[IO].tempFile.use { indexFile =>
                    fs2.Stream
                      .emits(index.toByteArray.toSeq)
                      .through(Files[IO].writeAll(indexFile))
                      .compile
                      .drain >>
                      CheckoutSources.instance(root, commit).flatMap { sources =>
                        IndexFill.filled(indexFile, sources).use { (filled, summary) =>
                          Files[IO].readAll(filled).compile.to(Array).map(bytes => (bytes, summary))
                        }
                      }
                  }
      } yield {
        val (bytes, summary) = result
        val texts            = wire.Index
          .parseFrom(ByteArrayInputStream(bytes))
          .getDocumentsList
          .asScala
          .map(d => d.getRelativePath -> d.getText)
          .toList
        expect.same(
          List(
            "src/A.java"                  -> "class A {}\n",
            "target/src_managed/Gen.java" -> "class Gen {}\n",
            "README.md"                   -> "# widgets\n"
          ),
          texts
        ) and expect.same(2, summary.filled) and expect.same(1, summary.unindexed) and
          expect.same(Some(Vector("target/src_managed/Gen.java")), summary.untracked)
      }
    }
  }

  /** Not a commit of any repository a test makes. */
  private val noCommit: String = "0" * 40

  /** A commit of exactly `files` (path, mode, content), and of a submodule at `submodule`,
    * made `HEAD` without touching the work tree. Written as objects, like [[commit]].
    */
  private def commitFiles(
      git: Git,
      files: List[(String, FileMode, Array[Byte])],
      submodule: Option[String] = None,
      missingBlob: Option[String] = None
  ): IO[String] =
    IO.blocking {
      val repository = git.getRepository
      val inserter   = repository.newObjectInserter()
      try {
        val index   = DirCache.newInCore()
        val builder = index.builder()
        files.foreach { (path, mode, bytes) =>
          val entry = DirCacheEntry(path)
          entry.setFileMode(mode)
          entry.setObjectId(inserter.insert(Constants.OBJ_BLOB, bytes))
          builder.add(entry)
        }
        submodule.foreach { path =>
          val entry = DirCacheEntry(path)
          entry.setFileMode(FileMode.GITLINK)
          entry.setObjectId(ObjectId.fromString("1" * 40))
          builder.add(entry)
        }
        missingBlob.foreach { path =>
          val entry = DirCacheEntry(path)
          entry.setFileMode(FileMode.REGULAR_FILE)
          entry.setObjectId(ObjectId.fromString("2" * 40))
          builder.add(entry)
        }
        builder.finish()
        val commit = CommitBuilder()
        commit.setTreeId(index.writeTree(inserter))
        commit.setAuthor(someone)
        commit.setCommitter(someone)
        commit.setMessage("files")
        val id = inserter.insert(commit)
        inserter.flush()
        val update = repository.updateRef(Constants.HEAD)
        update.setNewObjectId(id)
        update.forceUpdate()
        id.name
      } finally inserter.close()
    }

  /** A repository with one source file, and a sibling directory holding a secret that
    * nothing may read.
    */
  // The commit an upload is of (ADR 0025): `CheckoutCommit`.

  private val someone = PersonIdent("ci", "ci@example.com")

  /** A commit with `parents`, made `HEAD`. Written as objects, so that no git configuration
    * of the machine running the tests (signing, identity) has a say.
    */
  private def commit(git: Git, message: String, parents: String*): IO[String] =
    IO.blocking {
      val repository = git.getRepository
      val inserter   = repository.newObjectInserter()
      try {
        val builder = CommitBuilder()
        builder.setTreeId(inserter.insert(TreeFormatter()))
        builder.setParentIds(parents.map(ObjectId.fromString)*)
        builder.setAuthor(someone)
        builder.setCommitter(someone)
        builder.setMessage(message)
        val id = inserter.insert(builder)
        inserter.flush()
        val update = repository.updateRef(Constants.HEAD)
        update.setNewObjectId(id)
        update.forceUpdate()
        id.name
      } finally inserter.close()
    }

  private val gitCheckout: Resource[IO, (Path, Git)] =
    Files[IO].tempDirectory.flatMap { dir =>
      Resource
        .fromAutoCloseable(IO.blocking(Git.init().setDirectory(dir.toNioPath.toFile).call()))
        .map(dir -> _)
    }

  /** The payload GHE leaves on a pull request job's runner, naming `head` as its head. */
  private def eventPayload(head: String): Resource[IO, Path] =
    Files[IO].tempFile.evalTap(write(_, s"""{"pull_request": {"head": {"sha": "$head"}}}"""))

  /** `horizon upload` as parsed in an Actions job GHE started for `sha` on `event`, or
    * outside Actions altogether.
    */
  private def upload(job: Option[(String, String)], args: String*): UploadOptions = {
    val env = Map(
      "HORIZON_URL"       -> "https://horizon.example.com",
      "GITHUB_REPOSITORY" -> "acme/widgets"
    ) ++ job.toList.flatMap((event, sha) => List("GITHUB_EVENT_NAME" -> event, "GITHUB_SHA" -> sha))
    CliCommands.command.parse(
      List("upload", "--index", "index.scip", "--ref", "refs/heads/main") ++ args,
      env
    ) match {
      case Right(CliCommand.Upload(options)) => options
      case other                             => sys.error(s"not an upload: $other")
    }
  }

  /** The same in a pull request's job, started for merge commit `merge` and head `head`. */
  private def pullRequest(merge: String, head: String, root: Path, args: String*): IO[String] =
    eventPayload(head).use(payload =>
      CheckoutCommit.forUpload(
        upload(Some("pull_request" -> merge), args*).copy(eventPath = Some(payload)),
        root
      )
    )

  private def refusal(attempt: IO[String]): IO[String] =
    attempt.attempt.map {
      case Left(CliException(message)) => message
      case other                       => s"not refused: $other"
    }

  test("an upload is of the commit checked out, wherever it runs") {
    gitCheckout.use { case (root, git) =>
      for {
        base <- commit(git, "base")
        head <- commit(git, "work", base)
        // No Actions around it: a Jenkins job, or someone at their own machine.
        plain <- CheckoutCommit.forUpload(upload(None), root)
        push  <- CheckoutCommit.forUpload(upload(Some("push" -> head)), root)
        // An index built somewhere else says so.
        named <- CheckoutCommit.forUpload(upload(None, "--commit", base), root)
      } yield expect.all(plain == head, push == head, named == base)
    }
  }

  test("a push's job uploads a merge commit like any other commit") {
    gitCheckout.use { case (root, git) =>
      for {
        base    <- commit(git, "base")
        feature <- commit(git, "a feature", base)
        // A real merge commit, two parents, as merging a pull request leaves on `main`.
        merged <- commit(git, "Merge pull request #7", base, feature)
        pushed <- CheckoutCommit.forUpload(upload(Some("push" -> merged)), root)
      } yield expect.same(merged, pushed)
    }
  }

  test("a push's job that checked out another commit uploads that one, for the server to refuse") {
    gitCheckout.use { case (root, git) =>
      for {
        started <- commit(git, "what GHE started the job for")
        other   <- commit(git, "what the workflow checked out", started)
        commit  <- CheckoutCommit.forUpload(upload(Some("push" -> started)), root)
      } yield expect.same(other, commit)
    }
  }

  test("a pull request's job uploads the head commit it was started for, when it is checked out") {
    gitCheckout.use { case (root, git) =>
      for {
        base   <- commit(git, "base")
        merge  <- commit(git, "GHE's merge of the pull request", base)
        head   <- commit(git, "the pull request's head", base)
        commit <- pullRequest(merge, head, root)
      } yield expect.same(head, commit)
    }
  }

  test("a pull request's job is refused when its checkout is the merge commit") {
    gitCheckout.use { case (root, git) =>
      for {
        base  <- commit(git, "base")
        head  <- commit(git, "the pull request's head", base)
        merge <- commit(git, "GHE's merge of the pull request", base, head)
        // What `actions/checkout` leaves by default. No `--commit` talks its way past it.
        byDefault <- refusal(pullRequest(merge, head, root))
        asMerge   <- refusal(pullRequest(merge, head, root, "--commit", merge))
        asHead    <- refusal(pullRequest(merge, head, root, "--commit", head))
        // The same checkout in a push's job is that job's own commit.
        pushed <- CheckoutCommit.forUpload(upload(Some("push" -> merge)), root)
      } yield expect.all(
        byDefault.contains("merge commit") && byDefault.contains(merge),
        byDefault.contains("github.event.pull_request.head.sha"),
        asMerge.contains("merge commit"),
        asHead.contains("merge commit"),
        pushed == merge
      )
    }
  }

  test("a pull request's job may not upload its merge commit by naming it, either") {
    gitCheckout.use { case (root, git) =>
      for {
        base  <- commit(git, "base")
        merge <- commit(git, "GHE's merge of the pull request", base)
        head  <- commit(git, "the pull request's head", base)
        named <- refusal(pullRequest(merge, head, root, "--commit", merge))
      } yield expect(named.contains("merge commit"))
    }
  }

  test("a pull request's job is refused when its checkout is not the head it was started for") {
    gitCheckout.use { case (root, git) =>
      for {
        base  <- commit(git, "base")
        merge <- commit(git, "GHE's merge of the pull request", base)
        head  <- commit(git, "the pull request's head", base)
        // The branch has moved on since the job started, and that is what got checked out.
        newer   <- commit(git, "pushed since", head)
        refused <- refusal(pullRequest(merge, head, root))
        // Saying which commit was indexed is the way out.
        named <- pullRequest(merge, head, root, "--commit", newer)
      } yield expect.all(
        refused.contains(s"is at $newer") && refused.contains(head),
        named == newer
      )
    }
  }

  test("a pull request's job that cannot tell its head commit says to pass --commit") {
    gitCheckout.use { case (root, git) =>
      val job = upload(Some("pull_request" -> ("e" * 40)))
      for {
        _          <- commit(git, "the pull request's head")
        noPayload  <- refusal(CheckoutCommit.forUpload(job, root))
        unreadable <- Files[IO].tempFile.use(empty =>
                        refusal(CheckoutCommit.forUpload(job.copy(eventPath = Some(empty)), root))
                      )
      } yield expect.all(
        noPayload.contains("GITHUB_EVENT_PATH is not set") && noPayload.contains("--commit"),
        unreadable.contains("pull_request.head.sha")
      )
    }
  }

  test("outside a git checkout, a job's own word for its commit is taken, if it has one") {
    Files[IO].tempDirectory.use { root =>
      for {
        push  <- CheckoutCommit.forUpload(upload(Some("push" -> ("e" * 40))), root)
        named <- CheckoutCommit.forUpload(upload(None, "--commit", "d" * 40), root)
        plain <- refusal(CheckoutCommit.forUpload(upload(None), root))
        pull  <- pullRequest("e" * 40, "d" * 40, root)
      } yield expect.all(
        push == "e" * 40,
        named == "d" * 40,
        plain.contains("Pass --commit"),
        pull == "d" * 40
      )
    }
  }

  private val checkout: Resource[IO, (Path, Path)] =
    Files[IO].tempDirectory.evalMap { dir =>
      val repo    = dir / "repo"
      val outside = dir / "outside"
      for {
        _ <- Files[IO].createDirectories(repo / "src")
        _ <- Files[IO].createDirectories(outside)
        _ <- write(repo / "src" / "A.java", "class A {}\n")
        _ <- write(outside / "secret.txt", "do not upload\n")
      } yield (repo, outside)
    }

  private def write(path: Path, text: String): IO[Unit] =
    fs2.Stream
      .emit(text)
      .through(fs2.text.utf8.encode)
      .through(Files[IO].writeAll(path))
      .compile
      .drain

  private def lookup(root: Path, projectRoot: Path, relativePath: String): IO[SourceLookup] =
    CheckoutSources
      .instance(root, noCommit)
      .flatMap(_(metadata(projectRoot.toNioPath.toUri.toString)))
      .flatMap(_.read(relativePath))

  private def metadata(projectRoot: String): ScipMetadata =
    ScipMetadata(projectRoot, ToolInfo("scip-java", "1"))

  private def document(path: String): wire.Document =
    wire.Document.newBuilder.setRelativePath(path).setLanguage("java").build

  private def refused(lookup: SourceLookup) =
    lookup match {
      case SourceLookup.Refused(_) => success
      case other                   => failure(s"expected Refused, got $other")
    }
}
