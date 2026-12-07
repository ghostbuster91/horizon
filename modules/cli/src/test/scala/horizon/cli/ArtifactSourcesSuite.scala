package horizon.cli

import java.io.ByteArrayInputStream
import java.util.zip.{ZipEntry, ZipOutputStream}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import org.scip_code.scip as wire
import weaver.SimpleIOSuite

/** The parts of the artifact indexer that are decided without running scip-java: what an
  * artifact can be indexed from, where its sources go, and what scip-java is told.
  */
object ArtifactSourcesSuite extends SimpleIOSuite {

  pureTest("an artifact is indexed if it has TASTy or Java or Kotlin sources, and only then") {
    val scala3  = List("cats/Functor.class", "cats/Functor.tasty")
    val classes = List("org/junit/Assert.class")
    expect.all(
      ArtifactSources.unsupported(scala3, List("cats/Functor.scala")).isEmpty,
      ArtifactSources.unsupported(classes, List("org/junit/Assert.java")).isEmpty,
      ArtifactSources.unsupported(classes, List("okio/Buffer.kt")).isEmpty,
      ArtifactSources
        .unsupported(classes, List("scalaz/Monad.scala"))
        .exists(_.contains("Scala 2")),
      ArtifactSources.unsupported(classes, List("META-INF/MANIFEST.MF")).nonEmpty,
      // A multi-release jar's second copies are not sources of their own.
      ArtifactSources.unsupported(classes, List("META-INF/versions/9/module-info.java")).nonEmpty
    )
  }

  pureTest("the sources unpacked for the fill are the Java, Kotlin and Scala ones") {
    expect.all(
      ArtifactSources.isSource("alloy/openapi/OpenEnums.scala"),
      ArtifactSources.isSource("org/junit/Assert.java"),
      ArtifactSources.isSource("okio/Buffer.kt"),
      !ArtifactSources.isSource("META-INF/MANIFEST.MF"),
      !ArtifactSources.isSource("META-INF/versions/9/Foo.scala"),
      !ArtifactSources.isSource("alloy/openapi/README.md")
    )
  }

  pureTest("nothing is written outside the directory a jar is unpacked into") {
    val root = Path("/work/src")
    expect.all(
      ArtifactSources.confined(root, "org/junit/Assert.java") == Some(
        root / "org/junit/Assert.java"
      ),
      ArtifactSources.confined(root, "../../etc/passwd").isEmpty,
      ArtifactSources.confined(root, "a/../../escape.java").isEmpty,
      ArtifactSources.confined(root, "/etc/passwd").isEmpty,
      ArtifactSources.confined(root, "").isEmpty,
      ArtifactSources.confined(root, ".").isEmpty
    )
  }

  test("unpacking writes the entries asked for, where asked, and skips one that would escape") {
    Files[IO].tempDirectory.use { dir =>
      val jar  = dir / "lib-sources.jar"
      val root = dir / "src"
      for {
        _ <- zip(
               jar,
               List(
                 "org/junit/Assert.java" -> "class Assert {}",
                 "META-INF/MANIFEST.MF"  -> "Manifest-Version: 1.0",
                 "../escape.java"        -> "class Escape {}"
               )
             )
        listed  <- ArtifactSources.entries(jar)
        written <-
          ArtifactSources.unpack(jar, root, entry => Option.when(entry.endsWith(".java"))(entry))
        text    <- Files[IO].readUtf8(root / "org/junit/Assert.java").compile.string
        escaped <- Files[IO].exists(dir / "escape.java")
        moved   <- Files[IO].tempDirectory.use { elsewhere =>
                   ArtifactSources.unpack(
                     jar,
                     elsewhere,
                     entry => Option.when(entry.startsWith("org/"))("a/b.java")
                   ) *>
                     Files[IO].readUtf8(elsewhere / "a/b.java").compile.string
                 }
      } yield expect.all(
        listed.toSet == Set("org/junit/Assert.java", "META-INF/MANIFEST.MF", "../escape.java"),
        written == 1,
        text == "class Assert {}",
        !escaped,
        moved == "class Assert {}"
      )
    }
  }

  test("unpacking rejects an entry exceeding the per-file limit or the cumulative total limit") {
    Files[IO].tempDirectory.use { dir =>
      val jar = dir / "big-sources.jar"
      for {
        _ <- zip(
               jar,
               List(
                 "a/One.java" -> ("x" * 12),
                 "a/Two.java" -> ("y" * 12)
               )
             )
        tooBigFile <- Files[IO].tempDirectory.use { root =>
                        ArtifactSources
                          .unpack(
                            jar,
                            root,
                            Some(_),
                            maxFileBytes = 10,
                            maxTotalBytes = 100
                          )
                          .attempt
                          .flatMap(res => Files[IO].exists(root / "a/One.java").map(res -> _))
                      }
        tooBigTotal <- Files[IO].tempDirectory.use { root =>
                         ArtifactSources
                           .unpack(
                             jar,
                             root,
                             Some(_),
                             maxFileBytes = 20,
                             maxTotalBytes = 20
                           )
                           .attempt
                       }
      } yield expect.all(
        tooBigFile._1.left.exists(_.isInstanceOf[ArtifactSources.LimitExceeded]),
        !tooBigFile._2,
        tooBigTotal.left.exists(_.isInstanceOf[ArtifactSources.LimitExceeded])
      )
    }
  }

  pureTest("stdout without a trailing newline does not glue onto the first stderr line") {
    expect.all(
      ArtifactIndexBuilder.joinOutput("indexing...", "warning: x\n") == "indexing...\nwarning: x\n",
      ArtifactIndexBuilder
        .joinOutput("indexing...\n", "warning: x\n") == "indexing...\nwarning: x\n",
      ArtifactIndexBuilder.joinOutput("", "warning: x\n") == "warning: x\n"
    )
  }

  test("drainBounded keeps only the tail of a stream while draining it completely") {
    val stream = fs2.Stream("aaaa", "bbbb", "cccc").through(fs2.text.utf8.encode)
    ArtifactIndexBuilder.drainBounded(stream, maxChars = 6).map(expect.same("bbcccc", _))
  }

  pureTest("scip-java is given every input, so that it resolves nothing itself") {
    val own =
      ResolvedJar(MavenCoordinates("com.monovore", "decline_3", "2.6.2"), Path("/c/decline.jar"))
    val command = ArtifactIndexBuilder.indexArtifact(
      ArtifactIndexBuilder.Tools("/bin/scip-java", Path("/jdk")),
      own,
      Path("/c/decline-sources.jar"),
      Path("/w/dependencies.txt"),
      Path("/w/scip-java"),
      Path("/w/index.scip")
    )
    expect.same(
      List(
        "/bin/scip-java",
        "index-artifact",
        "--coordinates",
        "com.monovore:decline_3:2.6.2",
        "--binary-jar",
        "/c/decline.jar",
        "--sources-jar",
        "/c/decline-sources.jar",
        "--dependencies",
        "/w/dependencies.txt",
        "--no-default-repositories",
        "--java-home",
        "/jdk",
        "--temporary-directory",
        "/w/scip-java",
        "--output",
        "/w/index.scip"
      ),
      command
    )
  }

  test("an indexer refuses, at startup, a scip-java that has no index-artifact or is not runnable") {
    Files[IO].tempDirectory.use { dir =>
      val oldLauncher = dir / "scip-java-old"
      val notExec     = dir / "scip-java-noexec"
      val oldScript   = "#!/bin/sh\necho \"Error: no such subcommand $1\" >&2\nexit 1\n"
      for {
        _ <- fs2.Stream.emit(oldScript).through(Files[IO].writeUtf8(oldLauncher)).compile.drain
        _ <- IO.blocking(oldLauncher.toNioPath.toFile.setExecutable(true))
        _ <-
          fs2.Stream.emit("#!/bin/sh\nexit 0\n").through(Files[IO].writeUtf8(notExec)).compile.drain
        old    <- ArtifactIndexBuilder.locate(Some(oldLauncher), sys.env).attempt
        noExec <- ArtifactIndexBuilder.locate(Some(notExec), sys.env).attempt
        aDir   <- ArtifactIndexBuilder.locate(Some(dir), sys.env).attempt
      } yield expect.all(
        old.left.exists(e =>
          e.getMessage.contains("no `index-artifact`") &&
            e.getMessage.contains("no such subcommand index-artifact")
        ),
        noExec.left.exists(e =>
          e.isInstanceOf[CliException] && e.getMessage.contains("not an executable")
        ),
        aDir.left.exists(e =>
          e.isInstanceOf[CliException] && e.getMessage.contains("not an executable")
        )
      )
    }
  }

  test("locate accepts a scip-java with index-artifact and resolves relative paths to absolute") {
    Files[IO].tempDirectory.use { dir =>
      val launcher = dir / "scip-java"
      val script   =
        "#!/bin/sh\n[ \"$1\" = \"index-artifact\" ] && [ \"$2\" = \"--help\" ] && exit 0\nexit 1\n"
      for {
        _       <- fs2.Stream.emit(script).through(Files[IO].writeUtf8(launcher)).compile.drain
        _       <- IO.blocking(launcher.toNioPath.toFile.setExecutable(true))
        cwd     <- Files[IO].currentWorkingDirectory
        rel      = cwd.relativize(launcher.absolute)
        located <- ArtifactIndexBuilder.locate(Some(rel), sys.env)
      } yield expect.all(
        Path(located.scipJava).isAbsolute,
        located.scipJava == launcher.absolute.normalize.toString,
        located.javaHome.isAbsolute
      )
    }
  }

  test(
    "build creates the temporary directory and its output fills Java text even when project_root is outside src"
  ) {
    Files[IO].tempDirectory.use { dir =>
      val binJar   = dir / "lib.jar"
      val srcJar   = dir / "lib-sources.jar"
      val depJar   = dir / "dep.jar"
      val template = dir / "template.scip"
      val launcher = dir / "scip-java"
      val work     = dir / "work"
      val javaText = "package com.acme;\npublic class Foo {}\n"
      val stub     =
        s"""#!/bin/sh
           |set -eu
           |if [ "$$1" = "index-artifact" ] && [ "$${2:-}" = "--help" ]; then exit 0; fi
           |deps=""
           |temp=""
           |out=""
           |while [ "$$#" -gt 0 ]; do
           |  case "$$1" in
           |    --dependencies) deps="$$2"; shift 2 ;;
           |    --temporary-directory) temp="$$2"; shift 2 ;;
           |    --output) out="$$2"; shift 2 ;;
           |    *) shift ;;
           |  esac
           |done
           |[ -d "$$temp" ] || { echo "missing temp dir $$temp" >&2; exit 2; }
           |[ -f "$$deps" ] || { echo "missing deps file $$deps" >&2; exit 3; }
           |grep -q "org.dep\tdep\t1.0.0\t${depJar.toString}" "$$deps" || { echo "bad deps" >&2; exit 4; }
           |cp "${template.toString}" "$$out"
           |""".stripMargin
      val scip = wire.Index.newBuilder
        .setMetadata(
          wire.Metadata.newBuilder
            // Deliberately points at scip-java's own temp dir, which still exists on disk.
            .setProjectRoot((work / "scip-java").toNioPath.toUri.toString)
            .setToolInfo(wire.ToolInfo.newBuilder.setName("scip-java").setVersion("1"))
        )
        .addDocuments(
          wire.Document.newBuilder.setRelativePath("com/acme/Foo.java").setLanguage("java")
        )
        .build
      for {
        _ <- zip(binJar, List("com/acme/Foo.class" -> "bytecode"))
        _ <- zip(srcJar, List("com/acme/Foo.java" -> javaText))
        _ <- zip(depJar, List("org/dep/Dep.class" -> "bytecode"))
        _ <- fs2.Stream
               .emits(scip.toByteArray.toSeq)
               .through(Files[IO].writeAll(template))
               .compile
               .drain
        _       <- fs2.Stream.emit(stub).through(Files[IO].writeUtf8(launcher)).compile.drain
        _       <- IO.blocking(launcher.toNioPath.toFile.setExecutable(true))
        _       <- Files[IO].createDirectories(work)
        tools   <- ArtifactIndexBuilder.locate(Some(launcher), sys.env)
        artifact = FetchedArtifact(
                     ResolvedJar(MavenCoordinates("com.acme", "lib", "1.0.0"), binJar),
                     Some(srcJar),
                     List(ResolvedJar(MavenCoordinates("org.dep", "dep", "1.0.0"), depJar))
                   )
        built  <- ArtifactIndexBuilder.instance(tools, 1.minute).build(artifact, work)
        filled <- built match {
                    case Left(err)    => IO.raiseError(new RuntimeException(s"build failed: $err"))
                    case Right(index) =>
                      CheckoutSources.directory(index.sourceRoot).flatMap { sources =>
                        IndexFill.filled(index.index, sources).use { (filledPath, summary) =>
                          Files[IO].readAll(filledPath).compile.to(Array).map(_ -> summary)
                        }
                      }
                  }
      } yield {
        val (bytes, summary) = filled
        val docs             = wire.Index.parseFrom(ByteArrayInputStream(bytes)).getDocumentsList.asScala.toList
        expect.all(
          summary.filled == 1,
          summary.missing.isEmpty,
          summary.refused.isEmpty,
          docs.map(d => d.getRelativePath -> d.getText) == List("com/acme/Foo.java" -> javaText)
        )
      }
    }
  }

  pureTest("references are attributed through a dependencies file, one dependency a line") {
    val cats =
      ResolvedJar(MavenCoordinates("org.typelevel", "cats-core_3", "2.13.0"), Path("/c/cats.jar"))
    val kernel =
      ResolvedJar(MavenCoordinates("org.typelevel", "cats-kernel_3", "2.13.0"), Path("/c/k.jar"))
    expect.all(
      ArtifactIndexBuilder.dependenciesTxt(List(cats, kernel)) ==
        "org.typelevel\tcats-core_3\t2.13.0\t/c/cats.jar\norg.typelevel\tcats-kernel_3\t2.13.0\t/c/k.jar\n",
      // An empty file, not a missing one: no dependencies, and nothing to resolve.
      ArtifactIndexBuilder.dependenciesTxt(Nil) == ""
    )
  }

  pureTest("a fetched file is the jar of the coordinates a Maven repository files it under") {
    val guava = MavenCoordinates("com.google.guava", "guava", "33.0.0-jre")
    val files = List(
      "https://repo1.maven.org/maven2/com/google/guava/failureaccess/1.0.2/failureaccess-1.0.2.jar" ->
        Path("/c/failureaccess.jar"),
      "https://repo1.maven.org/maven2/com/google/guava/guava/33.0.0-jre/guava-33.0.0-jre.jar" ->
        Path("/c/guava.jar")
    )
    expect.all(
      ArtifactSource.jarOf(guava, files) == Some(Path("/c/guava.jar")),
      ArtifactSource.jarOf(guava.copy(version = "32.0.0-jre"), files).isEmpty,
      ArtifactSource.sourcesName(guava) == "guava-33.0.0-jre-sources.jar"
    )
  }

  pureTest("only a library no repository has is said to be unpublished") {
    val guava    = MavenCoordinates("com.acme", "internal-lib", "1.0.0")
    val notFound = ArtifactSource.classify(
      guava,
      coursierapi.error.CoursierError
        .of("Error fetching artifacts:\nnot found: https://repo1.maven.org/dep.jar")
    )
    expect.all(
      notFound.isInstanceOf[FetchFailure.NotPublished],
      notFound.detail.contains("https://repo1.maven.org/dep.jar"),
      ArtifactSource
        .classify(guava, coursierapi.error.CoursierError.of("download error: Connection refused"))
        .isInstanceOf[FetchFailure.Unreachable]
    )
  }

  private def zip(jar: Path, entries: List[(String, String)]): IO[Unit] =
    IO.blocking {
      val out = ZipOutputStream(java.nio.file.Files.newOutputStream(jar.toNioPath))
      try
        entries.foreach { (name, text) =>
          out.putNextEntry(ZipEntry(name))
          out.write(text.getBytes("UTF-8"))
          out.closeEntry()
        }
      finally out.close()
    }.void
}
