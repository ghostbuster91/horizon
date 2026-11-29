package horizon.lsp

import weaver.FunSuite

/** The language server's pure pieces: the buffer → snapshot line map, the `horizon:` URI,
  * and reading `owner/name` off a git remote.
  */
object PureSuite extends FunSuite {

  private val snapshot = List("a", "b", "c", "d", "e").mkString("\n") + "\n"

  test("identical texts map every line to itself") {
    val map = LineMap.between(snapshot, snapshot)
    expect.all((0 to 4).forall(l => map.toSnapshot(l).contains(l)))
  }

  test("lines inserted above shift the lines below; the inserted lines have no counterpart") {
    val buffer = List("a", "new1", "new2", "b", "c", "d", "e").mkString("\n") + "\n"
    val map    = LineMap.between(snapshot, buffer)
    expect.all(
      map.toSnapshot(0).contains(0),
      map.toSnapshot(1).isEmpty,
      map.toSnapshot(2).isEmpty,
      map.toSnapshot(3).contains(1),
      map.toSnapshot(6).contains(4)
    )
  }

  test("deleted and edited lines: the edit has no answer, the rest moves up") {
    // "b" deleted, "d" edited.
    val buffer = List("a", "c", "D!", "e").mkString("\n") + "\n"
    val map    = LineMap.between(snapshot, buffer)
    expect.all(
      map.toSnapshot(0).contains(0),
      map.toSnapshot(1).contains(2),
      map.toSnapshot(2).isEmpty,
      map.toSnapshot(3).contains(4)
    )
  }

  test("horizon: URIs round-trip, with awkward path segments percent-encoded") {
    val uri =
      HorizonUri(RepoSlug("sbt", "zinc"), "a" * 40, "internal/src/main/scala/My File+1.scala")
    expect.all(
      uri.render == s"horizon://sbt/zinc@${"a" * 40}/internal/src/main/scala/My%20File%2B1.scala",
      HorizonUri.parse(uri.render).contains(uri)
    )
  }

  test("malformed horizon: URIs are refused, path traversal included") {
    expect.all(
      HorizonUri.parse("horizon://sbt/zinc/no-sha/x.scala").isEmpty,
      HorizonUri.parse(s"horizon://sbt/zinc@${"a" * 40}/../x.scala").isEmpty,
      HorizonUri.parse("file:///tmp/x.scala").isEmpty
    )
  }

  test("owner/name comes off every remote URL form git accepts") {
    expect.all(
      RemoteUrl.slug("https://github.com/sbt/zinc.git").contains(RepoSlug("sbt", "zinc")),
      RemoteUrl.slug("https://ghe.example.com/acme/widgets").contains(RepoSlug("acme", "widgets")),
      RemoteUrl.slug("git@github.com:sbt/sbt.git").contains(RepoSlug("sbt", "sbt")),
      RemoteUrl
        .slug("ssh://git@ghe.example.com:2222/acme/widgets.git")
        .contains(RepoSlug("acme", "widgets")),
      RemoteUrl.slug("/srv/git/local.git").isEmpty
    )
  }
}
