package horizon.cli

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import weaver.SimpleIOSuite

import horizon.db.DependencyScope
import horizon.ingest.ResolvedDependency

/** Reading scip-java's `*dependencies.txt` files (ADR 0036), from real files on disk. */
object DependencyListsSuite extends SimpleIOSuite {

  private def write(file: Path, lines: String*): IO[Unit] =
    Files[IO].createDirectories(file.parent.get) *>
      fs2.Stream
        .emits(lines.map(_ + "\n"))
        .through(fs2.text.utf8.encode)
        .through(Files[IO].writeAll(file))
        .compile
        .drain

  private def checkout: fs2.Stream[IO, Path] = fs2.Stream.resource(Files[IO].tempDirectory)

  test("the build's own artifacts are left out, at any version, and every jar is a dependency") {
    checkout
      .evalMap { root =>
        val targetroot = root / "target" / "scip-targetroot"
        val classes    = root / "core" / "target" / "classes"
        for {
          _ <- Files[IO].createDirectories(classes)
          _ <- write(
                 targetroot / "core-1a2b.dependencies.txt",
                 s"com.acme\tcore_3\t1.4.0-SNAPSHOT\t$classes",
                 "org.apache.logging.log4j\tlog4j-core\t2.14.1\t/cache/log4j-core-2.14.1.jar",
                 "org.slf4j\tslf4j-api\t2.0.9\t/cache/slf4j-api-2.0.9.jar"
               )
          // A sibling project lists core as a dependency, at a published version.
          _ <- write(
                 targetroot / "app-3c4d.dependencies.txt",
                 s"com.acme\tapp_3\t1.4.0-SNAPSHOT\t${root / "app" / "target" / "classes"}",
                 "com.acme\tcore_3\t1.3.0\t/cache/core_3-1.3.0.jar",
                 "org.slf4j\tslf4j-api\t2.0.9\t/cache/slf4j-api-2.0.9.jar",
                 "",
                 "not a line",
                 ".\t.\t.\t/nowhere"
               )
          // Not a dependency file, though it is in the targetroot.
          _    <- write(targetroot / "core-1a2b.shards.txt", "x")
          read <- DependencyLists.read(Nil, root)
        } yield {
          val deps = read.map(_.dependencies.sortBy(_.name).toList)
          // app's own classes directory does not exist, so only core is known to be owned:
          // app_3 stays, which errs toward listing.
          expect.same(
            Some(
              List(
                ResolvedDependency("maven/com.acme/app_3", "1.4.0-SNAPSHOT"),
                ResolvedDependency("maven/org.apache.logging.log4j/log4j-core", "2.14.1"),
                ResolvedDependency("maven/org.slf4j/slf4j-api", "2.0.9")
              )
            ),
            deps
          ) and expect(read.exists(_.sources.size == 2)) and expect(read.exists(_.own == 1))
        }
      }
      .compile
      .lastOrError
  }

  test("a targetroot with sbt's scoped files is read from them alone, with their scopes") {
    checkout
      .evalMap { root =>
        val targetroot = root / "target" / "scip-targetroot"
        for {
          // As scip-java's sbt plugin writes them, from a real run.
          _ <- write(
                 targetroot / "scoped-8233e97c.dependency-scopes.txt",
                 "org.typelevel\tcats-effect_3\t3.7.1\tcompile",
                 "com.github.luben\tzstd-jni\t1.5.7-29\tprovided",
                 "ch.qos.logback\tlogback-classic\t1.5.38\truntime",
                 "org.typelevel\tweaver-cats_3\t0.13.1\ttest",
                 "org.example\tfuture\t1.0\tsomething-new"
               )
          _ <- write(
                 targetroot / "other-1a2b.dependency-scopes.txt",
                 "org.typelevel\tweaver-cats_3\t0.13.1\tcompile"
               )
          // The same build's plain file: not read, since the scoped ones say more.
          _ <- write(
                 targetroot / "scoped-8233e97c.dependencies.txt",
                 "org.example\tonly-plain\t9.9\t/cache/only-plain.jar"
               )
          read <- DependencyLists.read(Nil, root)
        } yield {
          val byName = read.toList.flatMap(_.dependencies).map(d => d.name -> d.scope).toMap
          expect.same(
            Map(
              "maven/org.typelevel/cats-effect_3"    -> Some(DependencyScope.Compile),
              "maven/com.github.luben/zstd-jni"      -> Some(DependencyScope.Provided),
              "maven/ch.qos.logback/logback-classic" -> Some(DependencyScope.Runtime),
              // Tests only in one project, shipped by the other.
              "maven/org.typelevel/weaver-cats_3" -> Some(DependencyScope.Compile),
              // A scope this does not know hides nothing.
              "maven/org.example/future" -> None
            ),
            byName
          ) and expect(read.exists(r => r.scoped == 2 && r.sources.size == 2))
        }
      }
      .compile
      .lastOrError
  }

  test("no dependency file anywhere is no list, not an empty one") {
    checkout
      .evalMap(root => DependencyLists.read(Nil, root).map(read => expect(read.isEmpty)))
      .compile
      .lastOrError
  }

  test("an explicit file, or a targetroot holding them, is read; a missing one is an error") {
    checkout
      .evalMap { root =>
        val file = root / "elsewhere" / "deps.dependencies.txt"
        for {
          _       <- write(file, "junit\tjunit\t4.13.2\t/cache/junit.jar")
          byFile  <- DependencyLists.read(List(file), root)
          byDir   <- DependencyLists.read(List(file.parent.get), root)
          missing <- DependencyLists.read(List(root / "nope"), root).attempt
          expected = Some(Vector(ResolvedDependency("maven/junit/junit", "4.13.2")))
        } yield expect.all(
          byFile.map(_.dependencies) == expected,
          byDir.map(_.dependencies) == expected,
          missing.isLeft
        )
      }
      .compile
      .lastOrError
  }

  pureTest("a line is four tab-separated fields, the path optional") {
    expect.all(
      DependencyLists.parseLine("g\ta\t1.0\t/p.jar") == Some(
        DependencyLists.Line("g", "a", "1.0", Some("/p.jar"))
      ),
      DependencyLists.parseLine("g\ta\t1.0") == Some(DependencyLists.Line("g", "a", "1.0", None)),
      DependencyLists.parseLine("g\ta") == None,
      DependencyLists.parseLine("g\t\t1.0\t/p") == None
    )
  }
}
