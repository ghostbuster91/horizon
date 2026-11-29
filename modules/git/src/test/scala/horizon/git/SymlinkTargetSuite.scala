package horizon.git

import weaver.SimpleIOSuite

object SymlinkTargetSuite extends SimpleIOSuite {

  pureTest("a target is relative to the link's own directory") {
    expect.all(
      SymlinkTarget.resolve("a/b/Link.scala", "Real.scala") == Some("a/b/Real.scala"),
      SymlinkTarget.resolve("a/b/Link.scala", "../c/Real.scala") == Some("a/c/Real.scala"),
      SymlinkTarget.resolve("Link.scala", "src/Real.scala") == Some("src/Real.scala"),
      SymlinkTarget.resolve("a/Link", "./x//y/../Real") == Some("a/x/Real")
    )
  }

  pureTest("a target outside the repository resolves to nothing") {
    expect.all(
      SymlinkTarget.resolve("a/Link", "../../outside").isEmpty,
      SymlinkTarget.resolve("Link", "..").isEmpty,
      SymlinkTarget.resolve("a/Link", "/etc/hostname").isEmpty
    )
  }

  pureTest("a target that climbs back to the root names the root, which is no file") {
    expect(SymlinkTarget.resolve("a/Link", "..").isEmpty)
  }
}
