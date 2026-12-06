package horizon.browser

import weaver.SimpleIOSuite

object GitHubPageSuite extends SimpleIOSuite {

  private val Commit = "241ff0207d1139d2ae5a3536f21f14889e61a0c0"

  /** The shape github.com's code view embeds today: the route payloads one level down. */
  private def nested(path: String, commit: String = Commit): String =
    s"""{"payload":{
       |  "codeViewBlobRoute":{"symbols":{"symbols":[]}},
       |  "codeViewLayoutRoute":{"repo":{"name":"zinc","ownerLogin":"sbt"},"path":"$path",
       |    "refInfo":{"name":"develop","currentOid":"$commit"}},
       |  "codeViewBlobLayoutRoute.StyledBlob":{"rawLines":["x"]}
       |}}""".stripMargin

  /** The shape older GHE versions embed: the route's fields on `payload` itself. */
  private def flat(path: String): String =
    s"""{"payload":{"path":"$path","refInfo":{"name":"main","currentOid":"$Commit"}}}"""

  pureTest("a blob address splits into owner, repository and the rest, decoded") {
    expect.all(
      GitHubPage
        .blobAddress("/sbt/zinc/blob/develop/build.sbt")
        .contains(("sbt", "zinc", "develop/build.sbt")),
      GitHubPage
        .blobAddress("/o/r/blob/feature%2Fx/a%20b/C.java")
        .contains(("o", "r", "feature/x/a b/C.java")),
      GitHubPage.blobAddress("/sbt/zinc/tree/develop/src").isEmpty,
      GitHubPage.blobAddress("/sbt/zinc").isEmpty,
      GitHubPage.blobAddress("/sbt/zinc/blob").isEmpty
    )
  }

  pureTest("the file comes from the payload, whatever its nesting") {
    val address  = "/sbt/zinc/blob/develop/build.sbt"
    val expected = PageFile("sbt", "zinc", Commit, "build.sbt")
    expect.all(
      GitHubPage.file(address, address, nested("build.sbt")).contains(expected),
      GitHubPage.file(address, address, flat("build.sbt")).contains(expected)
    )
  }

  pureTest("a branch with slashes is told from the path by the payload's path") {
    val address = "/o/r/blob/feature/deep/branch/src/main/A.scala"
    expect(
      GitHubPage
        .file(address, address, nested("src/main/A.scala"))
        .contains(PageFile("o", "r", Commit, "src/main/A.scala"))
    )
  }

  pureTest("a payload left behind by in-page navigation describes no file") {
    expect(
      GitHubPage
        .file("/o/r/blob/main/B.java", "/o/r/blob/main/A.java", nested("A.java"))
        .isEmpty
    )
  }

  pureTest("a payload for another path, a short sha, or no JSON, describes no file") {
    val address = "/o/r/blob/main/A.java"
    expect.all(
      GitHubPage.file(address, address, nested("B.java")).isEmpty,
      GitHubPage.file(address, address, nested("A.java", commit = "241ff02")).isEmpty,
      GitHubPage.file(address, address, "<html>").isEmpty
    )
  }

  pureTest("an address and its initial path compare decoded") {
    expect(
      GitHubPage
        .file("/o/r/blob/main/a%20b.txt", "/o/r/blob/main/a b.txt", nested("a b.txt"))
        .contains(PageFile("o", "r", Commit, "a b.txt"))
    )
  }
}
