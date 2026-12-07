package horizon.cli

import java.util.zip.{ZipEntry, ZipOutputStream}

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import weaver.SimpleIOSuite

/** The parts of the artifact indexer that are decided without running scip-java: what an
  * artifact can be indexed from, where its sources go, and what scip-java is told.
  */
object ArtifactSourcesSuite extends SimpleIOSuite {

  import ArtifactSources.Plan

  pureTest("an artifact is indexed from TASTy if it has any, and from Java sources otherwise") {
    val scala3  = List("cats/Functor.class", "cats/Functor.tasty")
    val classes = List("org/junit/Assert.class")
    expect.all(
      ArtifactSources.plan(scala3, Some(List("cats/Functor.scala"))) == Right(Plan.Tasty),
      ArtifactSources.plan(classes, Some(List("org/junit/Assert.java"))) == Right(Plan.Javac),
      ArtifactSources.plan(classes, Some(List("okio/Buffer.kt"))) == Right(Plan.Javac),
      ArtifactSources.plan(classes, None).left.exists(_.contains("no sources jar")),
      ArtifactSources.plan(scala3, None).left.exists(_.contains("no sources jar")),
      ArtifactSources
        .plan(classes, Some(List("scalaz/Monad.scala")))
        .left
        .exists(_.contains("Scala 2")),
      ArtifactSources.plan(classes, Some(List("META-INF/MANIFEST.MF"))).isLeft,
      // A multi-release jar's second copies are not sources of their own.
      ArtifactSources.plan(classes, Some(List("META-INF/versions/9/module-info.java"))).isLeft
    )
  }

  pureTest("the paths scip-java's TASTy reader missed are read off its warnings") {
    val output =
      """warning: skipping core/shared/src/main/scala/com/monovore/decline/opts.scala: no such file under /tmp/work/src
        |warning: skipping core/jvm/src/main/scala/com/monovore/decline/PlatformArguments.scala: no such file under /tmp/work/src
        |warning: skipping core/shared/src/main/scala/com/monovore/decline/opts.scala: no such file under /tmp/work/src
        |warning: something else entirely
        |WARNING: A terminally deprecated method in sun.misc.Unsafe has been called
        |""".stripMargin
    expect.same(
      List(
        "core/shared/src/main/scala/com/monovore/decline/opts.scala",
        "core/jvm/src/main/scala/com/monovore/decline/PlatformArguments.scala"
      ),
      ArtifactSources.missingTastySources(output)
    )
  }

  pureTest("a build's path is matched to the longest tail of it the sources jar has") {
    val entries           = List("com/monovore/decline/opts.scala", "BinCompat.scala", "opts.scala")
    val (placed, missing) = ArtifactSources.placeTastySources(
      List(
        "core/shared/src/main/scala/com/monovore/decline/opts.scala",
        "core/shared/src/main/scala-3/BinCompat.scala",
        "core/shared/src/main/scala/com/monovore/decline/Generated.scala"
      ),
      entries
    )
    expect.all(
      placed == List(
        "com/monovore/decline/opts.scala" -> "core/shared/src/main/scala/com/monovore/decline/opts.scala",
        "BinCompat.scala"                 -> "core/shared/src/main/scala-3/BinCompat.scala"
      ),
      missing == List("core/shared/src/main/scala/com/monovore/decline/Generated.scala")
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

  pureTest("stdout without a trailing newline does not glue onto the first stderr warning") {
    val joined = ArtifactIndexBuilder.joinOutput(
      "indexing...",
      "warning: skipping core/Foo.scala: no such file under /tmp/src\n"
    )
    expect.same(List("core/Foo.scala"), ArtifactSources.missingTastySources(joined))
  }

  test("drainBounded keeps only the tail of a stream while draining it completely") {
    val stream = fs2.Stream("aaaa", "bbbb", "cccc").through(fs2.text.utf8.encode)
    ArtifactIndexBuilder.drainBounded(stream, maxChars = 6).map(expect.same("bbcccc", _))
  }

  test("a TASTy read indexed something when it left a SCIP shard under META-INF/scip") {
    def touch(file: Path): IO[Unit] =
      file.parent.traverse_(Files[IO].createDirectories) *>
        fs2.Stream.emit("x").through(Files[IO].writeUtf8(file)).compile.drain
    Files[IO].tempDirectory.use { dir =>
      val shard      = dir / "shard"
      val semanticdb = dir / "semanticdb"
      val stray      = dir / "stray"
      for {
        _ <- touch(shard / "META-INF/scip/core/src/main/scala/fs2/Stream.scala.scip")
        // What the check used to look for, and which the reader never writes.
        _ <-
          touch(semanticdb / "META-INF/semanticdb/core/src/main/scala/fs2/Stream.scala.semanticdb")
        _     <- touch(stray / "index.scip")
        _     <- Files[IO].createDirectories(dir / "empty/META-INF/scip")
        found <- List(shard, semanticdb, stray, dir / "empty", dir / "absent")
                   .traverse(ArtifactIndexBuilder.hasShards)
      } yield expect.same(List(true, false, false, false, false), found)
    }
  }

  pureTest("scip-java is told the classpath, the JDK, and to run no annotation processor") {
    val config = ArtifactIndexBuilder.javacConfig(List("/c/dep.jar", "/c/own.jar"), Path("/jdk"))
    expect.same(
      """{"javaHome":"/jdk","classpath":["/c/dep.jar","/c/own.jar"],"javacOptions":["-proc:none"]}""",
      config.noSpaces
    )
  }

  pureTest("a TASTy index's packages come from a dependencies file, the artifact's own first") {
    val own =
      ResolvedJar(MavenCoordinates("com.monovore", "decline_3", "2.6.2"), Path("/c/decline.jar"))
    val dep =
      ResolvedJar(MavenCoordinates("org.typelevel", "cats-core_3", "2.13.0"), Path("/c/cats.jar"))
    expect.same(
      "com.monovore\tdecline_3\t2.6.2\t/c/decline.jar\norg.typelevel\tcats-core_3\t2.13.0\t/c/cats.jar\n",
      ArtifactIndexBuilder.dependenciesTxt(FetchedArtifact(own, None, List(dep)))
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
