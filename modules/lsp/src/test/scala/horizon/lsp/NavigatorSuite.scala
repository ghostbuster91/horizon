package horizon.lsp

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files as JFiles, Path as JPath}

import cats.effect.{IO, Ref, Resource}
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
}
