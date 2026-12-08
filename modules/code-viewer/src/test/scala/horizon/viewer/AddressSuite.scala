package horizon.viewer

import weaver.FunSuite

object AddressSuite extends FunSuite {

  private val sha = "a" * 40

  test("an address names a repository, a commit and a path, each segment decoded") {
    expect.same(
      Some(Address("maven:com.acme", "lib", sha, "docs/a b/c#d.md")),
      Address.parse(s"/view/maven:com.acme/lib/$sha/docs/a%20b/c%23d.md")
    )
  }

  test("an address with no path, or not under /view, names no file") {
    expect.same(None, Address.parse(s"/view/acme/app/$sha")) and
      expect.same(None, Address.parse(s"/admin/acme/app/$sha/A.java")) and
      expect.same(None, Address.parse(s"/view/acme/app/$sha/%E0%A4%A.java"))
  }

  test("#L<n> names the 0-based line n - 1, and nothing else names one") {
    expect.same(Some(11), Address.line("#L12")) and
      expect.same(None, Address.line("")) and
      expect.same(None, Address.line("#L0")) and
      expect.same(None, Address.line("#top"))
  }
}
