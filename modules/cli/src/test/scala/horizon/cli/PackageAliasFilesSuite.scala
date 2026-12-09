package horizon.cli

import cats.effect.IO
import fs2.Stream
import fs2.io.file.{Files, Path}
import weaver.SimpleIOSuite

import horizon.ingest.{PackageAlias, ReleaseClaim}

/** The two small files `horizon upload` and `horizon indexed` read for ADR 0051 and 0050:
  * which package names are one package, and what a release publishes.
  */
object PackageAliasFilesSuite extends SimpleIOSuite {

  private def write(file: Path, text: String): IO[Unit] =
    Stream.emit(text).through(Files[IO].writeUtf8(file)).compile.drain

  pureTest("two fields are an alias, four a copy, and blank lines and comments say nothing") {
    val parsed = PackageAliasFiles.parse(
      """# written by the sbt plugin
        |maven/com.example/foo_3	maven/com.example/foo_2.13
        |
        |maven/com.example/bundle 7.0.0 maven/com.example/greeter 1.2.0
        |maven/com.example/foo_3	maven/com.example/foo_2.13
        |""".stripMargin
    )
    expect.same(
      Right(
        Vector(
          PackageAlias("maven/com.example/foo_3", "maven/com.example/foo_2.13"),
          PackageAlias(
            "maven/com.example/bundle",
            "maven/com.example/greeter",
            Some(("7.0.0", "1.2.0"))
          )
        )
      ),
      parsed
    )
  }

  pureTest("a line that is not a statement is an error naming it, never an alias left out") {
    expect(
      PackageAliasFiles.parse("a\tb\nmaven/x/y 1.0 maven/x/z\n").left.exists(_.contains("line 2"))
    ) and
      expect(PackageAliasFiles.parse("maven/x/y maven/x/y").isLeft) and
      // The sentinel package cannot be named in one.
      expect(PackageAliasFiles.parse(". maven/x/y").isLeft)
  }

  test("aliases are read from the targetroots' *.aliases.txt and from the files named outright") {
    Files[IO].tempDirectory.use { root =>
      val targetroot = root / "target" / "scip-targetroot"
      val named      = root / "registry.txt"
      for {
        _ <- Files[IO].createDirectories(targetroot)
        _ <- write(targetroot / "core.aliases.txt", "maven/acme/core_3 maven/acme/core_2.13\n")
        _ <- write(targetroot / "core.dependencies.txt", "com.acme\tdep\t1.0\t/x.jar\n")
        _ <- write(named, "maven/acme/bundle 7.0.0 maven/acme/greeter 1.2.0\n")
        // No --dependencies: scip-java's default targetroots under the source root.
        defaults  <- PackageAliasFiles.directories(Nil, root)
        byDefault <- PackageAliasFiles.read(List(named), defaults)
        // A targetroot named for the dependency lists is searched for aliases too, and a
        // dependency list named as a file brings no directory with it.
        list       = targetroot / "core.dependencies.txt"
        fromRoots <- PackageAliasFiles.directories(List(targetroot, list), root)
        byFile    <- PackageAliasFiles.directories(List(list), root)
        elsewhere <- PackageAliasFiles.read(Nil, byFile)
        missing   <- PackageAliasFiles.read(List(root / "absent.txt"), Nil).attempt
      } yield expect.all(
        fromRoots == List(targetroot),
        byFile.isEmpty,
        byDefault.aliases.map(_.name) == Vector("maven/acme/bundle", "maven/acme/core_3"),
        byDefault.copies == 1,
        PackageAliasFiles.describe(byDefault).exists(_.contains("1 aliases and 1 copies")),
        elsewhere.aliases.isEmpty,
        PackageAliasFiles.describe(elsewhere).isEmpty,
        missing.left.exists(_.getMessage.contains("--aliases"))
      )
    }
  }

  pureTest("a release's packages are a name and a version to a line") {
    expect.same(
      Right(List("maven/com.acme/core" -> "2.0.0", "maven/com.acme/util" -> "1.4.0")),
      ReleasePackages.parse(
        "# what v2.0.0 publishes\nmaven/com.acme/core 2.0.0\n\nmaven/com.acme/util\t1.4.0\n"
      )
    ) and expect(ReleasePackages.parse("maven/com.acme/core\n").left.exists(_.contains("line 1")))
  }

  test("a release claim is the file's packages, or the one version; an empty file is refused") {
    Files[IO].tempDirectory.use { root =>
      for {
        _        <- write(root / "packages.txt", "maven/com.acme/core 2.0.0\n")
        _        <- write(root / "empty.txt", "# nothing yet\n")
        packages <- ReleasePackages.claim(ReleaseOption.Packages(root / "packages.txt"))
        version  <- ReleasePackages.claim(ReleaseOption.Version("2.0.0"))
        empty    <- ReleasePackages.claim(ReleaseOption.Packages(root / "empty.txt")).attempt
      } yield expect.all(
        packages == ReleaseClaim.Packages(List("maven/com.acme/core" -> "2.0.0")),
        version == ReleaseClaim.Version("2.0.0"),
        empty.left.exists(_.getMessage.contains("lists no package"))
      )
    }
  }
}
