package horizon.lsp

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files as JFiles, Path as JPath}

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import org.eclipse.jgit.api.Git
import weaver.SimpleIOSuite

import horizon.client.{RepoSlug, WorkspaceRepo}

/** [[Navigator]] against a real git checkout (built with JGit in a temporary directory, as
  * `modules/git`'s tests build theirs) and a recording [[HorizonApi]] double: what is under
  * test is the scope rule, the snapshot choice and the position translation, not the API,
  * whose queries `api`'s suites run for real.
  */
object NavigatorSuite extends SimpleIOSuite {

  private val Workspace = RepoSlug("acme", "app")
  private val Library   = RepoSlug("acme", "lib")
  private val Path      = "src/App.scala"

  private val IndexedText = "object App {\n  Lib.greet()\n}\n"

  /** The library's one indexed commit, for the directory listings. */
  private val Snapshot = "f" * 40

  /** A checkout whose first commit is indexed and whose second (HEAD) is not. */
  private final case class Checkout(root: JPath, indexed: String, head: String)

  private def checkout: Resource[IO, Checkout] =
    fs2.io.file.Files[IO].tempDirectory.evalMap { dir =>
      IO.blocking {
        val root = dir.toNioPath.toRealPath()
        val git  = Git.init().setDirectory(root.toFile).setInitialBranch("main").call()
        try {
          val config = git.getRepository.getConfig
          config.setString("remote", "origin", "url", "git@github.com:acme/app.git")
          config.save()
          JFiles.createDirectories(root.resolve("src"))
          def commit(text: String, message: String): String = {
            JFiles.writeString(root.resolve(Path), text, UTF_8)
            git.add().addFilepattern(".").call()
            git
              .commit()
              .setMessage(message)
              .setAuthor("t", "t@example.com")
              .setSign(false)
              .call()
              .name
          }
          val indexed = commit(IndexedText, "indexed")
          val head    = commit("// a comment\n" + IndexedText, "not indexed")
          Checkout(root, indexed, head)
        } finally git.close()
      }
    }

  private final case class Call(
      name: String,
      doc: Option[DocumentRef],
      line: Int,
      exclude: Option[RepoSlug]
  )

  private def loc(repo: RepoSlug, path: String): RemoteLocation =
    RemoteLocation(repo, path, "f" * 40, RemoteRange(1, 2, 1, 7))

  private final class FakeApi(indexed: Set[String], calls: Ref[IO, List[Call]])
      extends HorizonApi[IO] {
    private def record(c: Call): IO[Unit] = calls.update(_ :+ c)

    def viewer: IO[String] = IO.pure("t")

    def nearestSnapshot(repo: RepoSlug, commits: List[String]): IO[Option[String]] =
      record(Call("nearestSnapshot", None, commits.size, None)).as(commits.find(indexed.contains))

    def documentText(doc: DocumentRef): IO[Option[FileText]] =
      record(Call("documentText", Some(doc), 0, None))
        .as(Some(FileText(IndexedText, Some("Scala"))))

    /** The library at `Snapshot`: a root, and one directory with names that need encoding. */
    def tree(repo: RepoSlug, revision: String, path: Option[String]): IO[Option[List[TreeEntry]]] =
      IO.pure(Option.when(repo == Library && revision == Snapshot)(path match {
        case None               => List(TreeEntry("build.sbt", false), TreeEntry("src", true))
        case Some("src/my dir") =>
          List(
            TreeEntry("src/my dir/b.scala", false),
            TreeEntry("src/my dir/sub", true),
            TreeEntry("src/my dir/A+1.scala", false)
          )
        case Some(_) => Nil
      }))

    /** `tree` for each path, as Horizon answers them: in one request, recorded once. */
    def trees(
        repo: RepoSlug,
        revision: String,
        paths: List[String]
    ): IO[Option[List[TreeListing]]] =
      record(Call("trees", None, paths.size, None)) *>
        paths
          .traverse(path =>
            tree(repo, revision, Option.when(path.nonEmpty)(path))
              .map(_.map(TreeListing(path, _)))
          )
          .map(_.sequence)

    def definition(doc: DocumentRef, line: Int, character: Int): IO[List[RemoteLocation]] =
      record(Call("definition", Some(doc), line, None))
        .as(List(loc(Workspace, "src/Local.scala"), loc(Library, "src/Lib.scala")))

    def references(
        doc: DocumentRef,
        line: Int,
        character: Int,
        exclude: Option[RepoSlug]
    ): IO[Drained] =
      record(Call("references", Some(doc), line, exclude))
        .as(Drained(List(loc(Library, "src/Use.scala")), false))

    def implementations(
        doc: DocumentRef,
        line: Int,
        character: Int,
        exclude: Option[RepoSlug]
    ): IO[Drained] =
      record(Call("implementations", Some(doc), line, exclude))
        .as(Drained(List(loc(Workspace, "src/Impl.scala"), loc(Library, "src/Impl.scala")), false))

    def hover(doc: DocumentRef, line: Int, character: Int): IO[Option[HoverInfo]] =
      record(Call("hover", Some(doc), line, None))
        .as(Some(HoverInfo(Some("greet"), Some("def greet(): Unit"), Nil)))

    def searchSymbols(query: String, first: Int): IO[List[SymbolHit]] =
      IO.pure(
        List(
          SymbolHit(Some("App"), Some(7), loc(Workspace, Path)),
          SymbolHit(Some("Lib"), Some(7), loc(Library, "Lib.scala"))
        )
      )

    def searchText(query: TextQuery): IO[TextHits] =
      record(Call("searchText", None, query.first, query.exclude))
        .as(TextHits(List(TextHit(loc(Library, "app.conf"), "topic = orders")), false, 1))

    /** The library's default branch is at `Snapshot`, the workspace's indexed commit has
      * `Path`, and `acme/gone` is unknown.
      */
    def files(repo: RepoSlug, revision: Option[String], paths: List[String]): IO[SnapshotFiles] =
      record(
        Call(
          "files",
          Some(DocumentRef(repo, revision.getOrElse("-"), paths.mkString(","))),
          0,
          None
        )
      ).as {
        val texts = Map(
          "src/Lib.scala" -> FileText("object Lib\n", Some("Scala")),
          Path            -> FileText(IndexedText, Some("Scala"))
        )
        (repo, revision) match {
          case (RepoSlug("acme", "gone"), _)          => SnapshotFiles.NoRepository
          case (r, None) if r.sameAs(Library)         => SnapshotFiles.Found(Snapshot, texts)
          case (Workspace, Some(sha)) if indexed(sha) => SnapshotFiles.Found(sha, texts)
          case _                                      => SnapshotFiles.NoSnapshot
        }
      }

    /** The same snapshots as `files`, each with two paths, one that needs encoding. */
    def findFiles(
        repo: RepoSlug,
        revision: Option[String],
        query: String,
        first: Int
    ): IO[Option[SnapshotPaths]] =
      record(
        Call("findFiles", Some(DocumentRef(repo, revision.getOrElse("-"), query)), first, None)
      ).as {
        val paths = List("src/Lib.scala", "src/my dir/A+1.scala").take(first)
        (repo, revision) match {
          case (r, None) if r.sameAs(Library)         => Some(SnapshotPaths(Snapshot, paths))
          case (Workspace, Some(sha)) if indexed(sha) => Some(SnapshotPaths(sha, paths))
          case _                                      => None
        }
      }
  }

  private def setup(indexed: Checkout => Set[String])(
      use: (Checkout, Navigator, Ref[IO, List[Call]], Ref[IO, List[String]]) => IO[
        weaver.Expectations
      ]
  ): IO[weaver.Expectations] =
    checkout.use { co =>
      for {
        calls    <- Ref.of[IO, List[Call]](Nil)
        messages <- Ref.of[IO, List[String]](Nil)
        repo     <- WorkspaceRepo.discover(co.root)
        nav      <-
          Navigator.instance(FakeApi(indexed(co), calls), repo.toList, m => messages.update(_ :+ m))
        result <- use(co, nav, calls, messages)
      } yield expect(repo.map(_.slug).contains(Workspace)) and result
    }

  private def fileUri(co: Checkout): String = co.root.resolve(Path).toUri.toString

  test(
    "a workspace file asks about the indexed ancestor, at the translated line, and keeps only other repos"
  ) {
    setup(co => Set(co.indexed)) { (co, nav, calls, _) =>
      val uri = fileUri(co)
      for {
        // The buffer is HEAD's text: one line more than the indexed snapshot, above `Lib.greet()`.
        _        <- nav.opened(uri, "// a comment\n" + IndexedText)
        defs     <- nav.definition(uri, 2, 6)
        refs     <- nav.references(uri, 2, 6)
        impls    <- nav.implementations(uri, 2, 6)
        edited   <- nav.definition(uri, 0, 3)
        hover    <- nav.hover(uri, 2, 6)
        recorded <- calls.get
      } yield {
        val doc = DocumentRef(Workspace, co.indexed, Path)
        expect.same(List(loc(Library, "src/Lib.scala")), defs) and
          expect.same(List(loc(Library, "src/Use.scala")), refs.locations) and
          expect.same(List(loc(Library, "src/Impl.scala")), impls) and
          // The comment line exists only in the buffer: no answer, and no API call for it.
          expect.same(Nil, edited) and
          expect.same(None, hover) and
          expect.same(
            List(
              Call("definition", Some(doc), 1, None),
              Call("references", Some(doc), 1, Some(Workspace)),
              Call("implementations", Some(doc), 1, Some(Workspace))
            ),
            recorded.filter(c =>
              Set("definition", "references", "implementations", "hover")(c.name)
            )
          ) and
          // HEAD did not move, so the snapshot was resolved once and the text fetched once.
          expect.same(1, recorded.count(_.name == "nearestSnapshot")) and
          expect.same(1, recorded.count(_.name == "documentText"))
      }
    }
  }

  test("a horizon: document is answered at full scope, hover included") {
    setup(co => Set(co.indexed)) { (_, nav, calls, _) =>
      val remote = HorizonUri(Library, "c" * 40, "src/Lib.scala").render
      for {
        defs     <- nav.definition(remote, 4, 2)
        refs     <- nav.references(remote, 4, 2)
        hover    <- nav.hover(remote, 4, 2)
        file     <- nav.readFile(remote)
        recorded <- calls.get
      } yield expect.same(2, defs.size) and
        expect(recorded.exists(c => c.name == "references" && c.exclude.isEmpty)) and
        expect(refs.locations.nonEmpty) and
        expect(hover.isDefined) and
        expect.same(Some(ReadFileResult(IndexedText, "scala")), file) and
        expect(recorded.forall(_.doc.forall(_.repo == Library)))
    }
  }

  test("no indexed ancestor: nothing is answered, and the editor is told once") {
    setup(_ => Set.empty) { (co, nav, calls, messages) =>
      val uri = fileUri(co)
      for {
        first    <- nav.definition(uri, 2, 6)
        second   <- nav.references(uri, 2, 6)
        told     <- messages.get
        recorded <- calls.get
      } yield expect.same(Nil, first) and
        expect.same(Nil, second.locations) and
        expect.same(1, told.size) and
        expect(told.head.contains("acme/app")) and
        // Both HEAD and its parent were offered, newest first.
        expect(recorded.headOption.exists(c => c.name == "nearestSnapshot" && c.line == 2)) and
        expect(!recorded.exists(_.name == "definition"))
    }
  }

  test("workspace symbols leave out the workspace's own repository") {
    setup(co => Set(co.indexed)) { (_, nav, _, _) =>
      nav.workspaceSymbols("App").map(hits => expect.same(List(Library), hits.map(_.location.repo)))
    }
  }

  test("a directory lists what is directly in it, directories first, by the URI that opens each") {
    val root = s"horizon://acme/lib@$Snapshot/"
    for {
      calls   <- Ref.of[IO, List[Call]](Nil)
      nav     <- Navigator.instance(FakeApi(Set.empty, calls), Nil, _ => IO.unit)
      top     <- nav.listFiles(root)
      nested  <- nav.listFiles(s"${root}src/my%20dir/")
      empty   <- nav.listFiles(s"${root}nothing/here/")
      unknown <- nav.listFiles(s"horizon://acme/lib@${"e" * 40}/")
      aFile   <- nav.listFiles(s"${root}build.sbt")
    } yield expect.same(
      Some(
        List(
          DirectoryEntry(s"${root}src/", "src", isDirectory = true),
          DirectoryEntry(s"${root}build.sbt", "build.sbt", isDirectory = false)
        )
      ),
      top
    ) and
      expect.same(
        Some(
          List(
            DirectoryEntry(s"${root}src/my%20dir/sub/", "sub", isDirectory = true),
            DirectoryEntry(s"${root}src/my%20dir/A%2B1.scala", "A+1.scala", isDirectory = false),
            DirectoryEntry(s"${root}src/my%20dir/b.scala", "b.scala", isDirectory = false)
          )
        ),
        nested
      ) and
      // Every entry opens: a file's URI reads as a file, a directory's as a directory.
      expect(nested.toList.flatten.forall { entry =>
        if entry.isDirectory then HorizonDirectory.parse(entry.uri).isDefined
        else HorizonUri.parse(entry.uri).isDefined
      }) and
      expect.same(Some(Nil), empty) and
      expect.same(None, unknown) and
      expect.same(None, aFile)
  }

  test("a file's ancestors are every directory above it, the root first, in one request") {
    val root = s"horizon://acme/lib@$Snapshot/"
    for {
      calls     <- Ref.of[IO, List[Call]](Nil)
      nav       <- Navigator.instance(FakeApi(Set.empty, calls), Nil, _ => IO.unit)
      ofFile    <- nav.listAncestors(s"${root}src/my%20dir/b.scala")
      asked     <- calls.get
      ofDir     <- nav.listAncestors(s"${root}src/my%20dir/")
      ofRoot    <- nav.listAncestors(root)
      atRoot    <- nav.listAncestors(s"${root}build.sbt")
      unknown   <- nav.listAncestors(s"horizon://acme/lib@${"e" * 40}/src/A.scala")
      notOurs   <- nav.listAncestors("file:///tmp/A.scala")
      rootCalls <- calls.get
    } yield {
      val rootListing = DirectoryListing(
        root,
        List(
          DirectoryEntry(s"${root}src/", "src", isDirectory = true),
          DirectoryEntry(s"${root}build.sbt", "build.sbt", isDirectory = false)
        )
      )
      expect.same(
        Some(
          List(
            rootListing,
            DirectoryListing(s"${root}src/", Nil),
            DirectoryListing(
              s"${root}src/my%20dir/",
              List(
                DirectoryEntry(s"${root}src/my%20dir/sub/", "sub", isDirectory = true),
                DirectoryEntry(
                  s"${root}src/my%20dir/A%2B1.scala",
                  "A+1.scala",
                  isDirectory = false
                ),
                DirectoryEntry(s"${root}src/my%20dir/b.scala", "b.scala", isDirectory = false)
              )
            )
          )
        ),
        ofFile
      ) and
        expect.same(List(Call("trees", None, 3, None)), asked) and
        expect.same(Some(List(rootListing, DirectoryListing(s"${root}src/", Nil))), ofDir) and
        expect.same(Some(Nil), ofRoot) and
        expect.same(Some(List(rootListing)), atRoot) and
        expect.same(None, unknown) and
        expect.same(None, notOurs) and
        // The root itself is in no directory: nothing to ask.
        expect.same(4, rootCalls.count(_.name == "trees"))
    }
  }

  test(
    "readFiles answers in the order asked, one request per repository and revision, the workspace's at its indexed ancestor"
  ) {
    setup(co => Set(co.indexed)) { (co, nav, calls, _) =>
      for {
        answers <- nav.readFiles(
                     List(
                       FileRequest("acme/lib", "src/Lib.scala", None),
                       FileRequest("nonsense", "x.scala", None),
                       FileRequest("acme/app", Path, None),
                       FileRequest("ACME/LIB", "/src/Missing.scala", Some(" ")),
                       FileRequest("acme/gone", "a.scala", None),
                       FileRequest("acme/lib", "src/Lib.scala", Some("v9"))
                     )
                   )
        // Read with the batch, so opening it asks Horizon nothing more.
        opened   <- nav.readFile(HorizonUri(Library, Snapshot, "src/Lib.scala").render)
        recorded <- calls.get
      } yield {
        val fileCalls = recorded.filter(_.name == "files").flatMap(_.doc)
        expect.same(
          List(
            Right(
              OpenedFile(
                HorizonUri(Library, Snapshot, "src/Lib.scala").render,
                Snapshot,
                "object Lib\n",
                "scala"
              )
            ),
            Left("the repository must be owner/name, not 'nonsense'"),
            Right(
              OpenedFile(
                HorizonUri(Workspace, co.indexed, Path).render,
                co.indexed,
                IndexedText,
                "scala"
              )
            ),
            Left(s"src/Missing.scala is not among the files Horizon has of ACME/LIB at $Snapshot"),
            Left("Horizon has no repository acme/gone, or you cannot see it"),
            Left("Horizon has no snapshot of acme/lib at v9")
          ),
          answers.map(_.outcome)
        ) and
          // As asked, not as normalized.
          expect.same(
            List("acme/lib", "nonsense", "acme/app", "ACME/LIB", "acme/gone", "acme/lib"),
            answers.map(_.repository)
          ) and
          expect.same("/src/Missing.scala", answers(3).path) and
          expect.same(
            Set(
              DocumentRef(Library, "-", "src/Lib.scala,src/Missing.scala"),
              DocumentRef(Workspace, co.indexed, Path),
              DocumentRef(RepoSlug("acme", "gone"), "-", "a.scala"),
              DocumentRef(Library, "v9", "src/Lib.scala")
            ),
            fileCalls.toSet
          ) and
          expect.same(4, fileCalls.size) and
          expect.same(Some(ReadFileResult("object Lib\n", "scala")), opened) and
          expect(!recorded.exists(_.name == "documentText"))
      }
    }
  }

  test("readFiles refuses more files than one request may name") {
    for {
      calls  <- Ref.of[IO, List[Call]](Nil)
      nav    <- Navigator.instance(FakeApi(Set.empty, calls), Nil, _ => IO.unit)
      many    = List.fill(Navigator.MaxReadFiles + 1)(FileRequest("acme/lib", "a.scala", None))
      failed <- nav.readFiles(many).attempt
      empty  <- nav.readFiles(Nil)
    } yield expect(failed.left.exists(_.isInstanceOf[InvalidParams])) and
      expect.same(Nil, empty)
  }

  private def textSearch(query: String, exclude: Option[String], limit: Option[Int]) =
    TextSearchRequest(query, false, false, None, exclude, Some("  "), limit)

  test("searchText checks the query and repositories, and caps the limit") {
    val request = textSearch
    for {
      calls    <- Ref.of[IO, List[Call]](Nil)
      nav      <- Navigator.instance(FakeApi(Set.empty, calls), Nil, _ => IO.unit)
      short    <- nav.searchText(request(" ab ", None, None)).attempt
      badRepo  <- nav.searchText(request("orders", Some("acme"), None)).attempt
      found    <- nav.searchText(request("orders", Some(" acme/app "), Some(1000)))
      _        <- nav.searchText(request("orders", Some(""), None))
      recorded <- calls.get
    } yield expect(short.left.exists(_.isInstanceOf[InvalidParams])) and
      expect(badRepo.left.exists(_.isInstanceOf[InvalidParams])) and
      expect.same(List("app.conf"), found.hits.map(_.location.path)) and
      expect.same(
        List(Call("searchText", None, 200, Some(Workspace)), Call("searchText", None, 50, None)),
        recorded
      )
  }

  test(
    "findFiles names each file by the URI that opens it, the workspace's at its indexed ancestor, and checks the request"
  ) {
    setup(co => Set(co.indexed)) { (co, nav, calls, _) =>
      for {
        library  <- nav.findFiles(FileSearchRequest(" acme/lib ", " Lib ", Some(" "), Some(1000)))
        own      <- nav.findFiles(FileSearchRequest("acme/app", "src", None, None))
        absent   <- nav.findFiles(FileSearchRequest("acme/lib", "Lib", Some("v9"), None))
        cut      <- nav.findFiles(FileSearchRequest("acme/lib", "Lib", None, Some(1)))
        exact    <- nav.findFiles(FileSearchRequest("acme/lib", "Lib", None, Some(2)))
        short    <- nav.findFiles(FileSearchRequest("acme/lib", " L ", None, None)).attempt
        badRepo  <- nav.findFiles(FileSearchRequest("acme", "Lib", None, None)).attempt
        recorded <- calls.get
      } yield {
        def found(repo: RepoSlug, commit: String): Option[FoundFiles] =
          Some(
            FoundFiles(
              commit,
              List(
                FoundFile(HorizonUri(repo, commit, "src/Lib.scala").render, "src/Lib.scala"),
                FoundFile(
                  s"horizon://${repo.owner}/${repo.name}@$commit/src/my%20dir/A%2B1.scala",
                  "src/my dir/A+1.scala"
                )
              ),
              truncated = false
            )
          )
        expect.same(found(Library, Snapshot), library) and
          expect.same(found(Workspace, co.indexed), own) and
          expect.same(None, absent) and
          // One more than the limit is asked, which says whether more matched.
          expect.same(
            found(Library, Snapshot).map(all =>
              all.copy(files = all.files.take(1), truncated = true)
            ),
            cut
          ) and
          expect.same(found(Library, Snapshot), exact) and
          expect(short.left.exists(_.isInstanceOf[InvalidParams])) and
          expect(badRepo.left.exists(_.isInstanceOf[InvalidParams])) and
          // The query trimmed, the limit capped or defaulted and one more asked for up to
          // Horizon's ceiling, and nothing asked for a request refused.
          expect.same(
            List(
              Call("findFiles", Some(DocumentRef(Library, "-", "Lib")), 200, None),
              Call("findFiles", Some(DocumentRef(Workspace, co.indexed, "src")), 51, None),
              Call("findFiles", Some(DocumentRef(Library, "v9", "Lib")), 51, None),
              Call("findFiles", Some(DocumentRef(Library, "-", "Lib")), 2, None),
              Call("findFiles", Some(DocumentRef(Library, "-", "Lib")), 3, None)
            ),
            recorded.filter(_.name == "findFiles")
          )
      }
    }
  }
}
