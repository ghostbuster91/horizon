package horizon.cli

import java.io.ByteArrayInputStream

import scala.jdk.CollectionConverters.*

import cats.effect.{IO, Resource}
import fs2.io.file.{Files, Path}
import org.scip_code.scip as wire
import weaver.SimpleIOSuite

import horizon.scip.index.{FillSummary, ScipMetadata, SourceLookup, ToolInfo}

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
      CheckoutSources.instance(repo / "src" / "A.java").attempt.map {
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
        .instance(repo)
        .flatMap(_(metadata("file:///no/such/container/mount/")))
        .flatMap(_.read("src/A.java"))
        .map(found => expect.same(SourceLookup.Found("class A {}\n"), found))
    }
  }

  test("a project root that is not a file URI refuses everything") {
    checkout.use { case (repo, _) =>
      CheckoutSources
        .instance(repo)
        .flatMap(_(metadata("https://example.com/repo/")))
        .flatMap(_.read("src/A.java"))
        .map(refused)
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
    CheckoutSources.instance(Path("/no/such/checkout")).attempt.map {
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
          sources <- CheckoutSources.instance(repo)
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
            CheckoutSources.instance(repo).flatMap { sources =>
              IndexFill.filled(indexFile, sources).use((filled, _) => IO.pure(filled))
            }
        }
        .flatMap(Files[IO].exists)
        .map(exists => expect(!exists))
    }
  }

  test("a missing index file is reported as such") {
    checkout.use { case (repo, _) =>
      CheckoutSources.instance(repo).flatMap { sources =>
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
                    .instance(repo, maxFileBytes = 50)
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
        Vector("../x" -> "resolves outside the source root /r")
      )
    )
    expect.same(
      List(
        "Source text: 2 filled from the checkout, 3 embedded by the indexer, 1 missing, 1 refused (of 7 documents).",
        "  missing: a/Gone.java",
        "  refused: ../x (resolves outside the source root /r)"
      ),
      lines
    )
  }

  /** A repository with one source file, and a sibling directory holding a secret that
    * nothing may read.
    */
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
      .instance(root)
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
