package horizon.api

import org.http4s.Uri
import weaver.FunSuite

object LinksSuite extends FunSuite {

  private val links = Links.of(
    Uri.unsafeFromString("https://ghe.example.com/"),
    Uri.unsafeFromString("https://horizon.example.com/callback?x=1")
  )

  private val sha = "a" * 40

  test("a tracked file opens on GHE and in Horizon, at its line") {
    expect.same(
      Some(s"https://ghe.example.com/acme/app/blob/$sha/src/App.java#L3"),
      links.hostUrl("acme", "app", sha, "src/App.java", Some(true), Some(2))
    ) and expect.same(
      s"https://horizon.example.com/view/acme/app/$sha/src/App.java#L3",
      links.horizonUrl("acme", "app", sha, "src/App.java", Some(2))
    )
  }

  test("a file git does not track has no page on the code host (ADR 0046)") {
    expect.same(
      None,
      links.hostUrl("acme", "app", sha, "target/src_managed/Gen.java", Some(false), Some(0))
    )
  }

  test("a file whose tracking is not known is taken to be tracked, as before ADR 0046") {
    expect(links.hostUrl("acme", "app", sha, "src/App.java", None, None).isDefined)
  }

  test("a Maven artifact is on no code host, and only in Horizon (ADR 0037)") {
    expect.same(
      None,
      links.hostUrl("maven:com.acme", "lib", sha, "com/acme/Lib.java", Some(true), Some(0))
    ) and expect.same(
      s"https://horizon.example.com/view/maven:com.acme/lib/$sha/com/acme/Lib.java#L1",
      links.horizonUrl("maven:com.acme", "lib", sha, "com/acme/Lib.java", Some(0))
    )
  }

  test("each path segment is encoded on its own, and slashes stay separators") {
    expect.same(
      s"https://horizon.example.com/view/acme/app/$sha/docs/a%20b/c%23d.md",
      links.horizonUrl("acme", "app", sha, "docs/a b/c#d.md", None)
    )
  }

  test("a location carries both, with the range's first line") {
    val location = links.location(
      "acme",
      "app",
      "src/App.java",
      Range(9, 4, 9, 8),
      sha,
      Some("refs/heads/main"),
      Some(true)
    )
    expect.same(
      Some(s"https://ghe.example.com/acme/app/blob/$sha/src/App.java#L10"),
      location.hostUrl
    ) and expect(location.horizonUrl.endsWith("#L10"))
  }
}
