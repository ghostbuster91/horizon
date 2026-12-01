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

  test("Navigator.languageId sanitizes extensionless paths and unsafe server values") {
    expect.all(
      Navigator.languageId("src/Foo.scala", None) == "scala",
      Navigator.languageId("src/Makefile", None) == "plaintext",
      Navigator.languageId("src/Foo.java", Some("../evil")) == "plaintext",
      Navigator.languageId("src/Foo.java", Some("foo/bar")) == "plaintext",
      Navigator.languageId("src/Foo.cpp", Some("c++")) == "c++"
    )
  }
}
