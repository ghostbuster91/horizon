package horizon.lsp

import weaver.FunSuite

import horizon.client.RepoSlug

/** The language server's own pure piece: the `horizon:` URI. */
object PureSuite extends FunSuite {

  test("horizon: URIs round-trip, with awkward path segments percent-encoded") {
    val uri =
      HorizonUri(RepoSlug("sbt", "zinc"), "a" * 40, "internal/src/main/scala/My File+1.scala")
    expect.all(
      uri.render == s"horizon://sbt/zinc@${"a" * 40}/internal/src/main/scala/My%20File%2B1.scala",
      HorizonUri.parse(uri.render).contains(uri)
    )
  }

  test("malformed horizon: URIs are refused, path traversal included") {
    val sha = "a" * 40
    expect.all(
      HorizonUri.parse("horizon://sbt/zinc/no-sha/x.scala").isEmpty,
      HorizonUri.parse(s"horizon://sbt/zinc@$sha/../x.scala").isEmpty,
      HorizonUri.parse(s"horizon://sbt/zinc@$sha/..%2F..%2Fetc%2Fpasswd").isEmpty,
      HorizonUri.parse(s"horizon://sbt/zinc@$sha/bad%2").isEmpty,
      HorizonUri.parse(s"horizon://sbt/zinc@$sha/bad%ZZ.scala").isEmpty,
      HorizonUri.parse(s"horizon://sbt/zinc@$sha/trailing/").isEmpty,
      HorizonUri.parse("file:///tmp/x.scala").isEmpty
    )
  }

  test("a directory's URI ends in a slash, the root's right after the commit") {
    val sha  = "a" * 40
    val zinc = RepoSlug("sbt", "zinc")
    val dir  = HorizonDirectory(zinc, sha, Some("internal/my dir"))
    val root = HorizonDirectory(zinc, sha, None)
    expect.all(
      dir.render == s"horizon://sbt/zinc@$sha/internal/my%20dir/",
      HorizonDirectory.parse(dir.render).contains(dir),
      root.render == s"horizon://sbt/zinc@$sha/",
      HorizonDirectory.parse(root.render).contains(root),
      HorizonDirectory(zinc, sha, Some("")).render == root.render,
      // Neither reads the other's: the slash is the whole difference.
      HorizonUri.parse(dir.render).isEmpty,
      HorizonDirectory.parse(s"horizon://sbt/zinc@$sha/internal/File.scala").isEmpty,
      HorizonDirectory.parse(s"horizon://sbt/zinc@$sha/../").isEmpty,
      HorizonDirectory.parse(s"horizon://sbt/zinc@$sha/a//").isEmpty,
      HorizonDirectory.parse(s"horizon://sbt/zinc@$sha/a/..%2F/").isEmpty,
      HorizonDirectory.parse(s"horizon://sbt/zinc@$sha").isEmpty
    )
  }

  test("Navigator.languageId maps filenames and extensions and sanitizes unsafe server values") {
    expect.all(
      Navigator.languageId("src/Foo.scala", None) == "scala",
      Navigator.languageId("build.sbt", None) == "scala",
      Navigator.languageId("build.gradle.kts", None) == "kotlin",
      Navigator.languageId(".github/workflows/ci.yml", None) == "yaml",
      Navigator.languageId("README.md", None) == "markdown",
      Navigator.languageId("scripts/check.py", None) == "python",
      Navigator.languageId("web/app.ts", None) == "typescript",
      Navigator.languageId("web/app.tsx", None) == "typescriptreact",
      Navigator.languageId("web/index.js", None) == "javascript",
      Navigator.languageId("crates/lib.rs", None) == "rust",
      Navigator.languageId("bin/run.sh", None) == "shellscript",
      Navigator.languageId("src/Makefile", None) == "makefile",
      Navigator.languageId("docker/Dockerfile", None) == "dockerfile",
      Navigator.languageId("docker/Dockerfile.dev", None) == "dockerfile",
      Navigator.languageId("src/LICENSE", None) == "plaintext",
      Navigator.languageId("src/Foo.java", Some("../evil")) == "plaintext",
      Navigator.languageId("src/Foo.java", Some("foo/bar")) == "plaintext",
      Navigator.languageId("src/Foo.cpp", Some("c++")) == "c++",
      Navigator.languageId("src/Foo.unknown", Some("Scala")) == "scala"
    )
  }
}
