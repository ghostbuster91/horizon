package horizon.scip

import weaver.SimpleIOSuite

/** How an artifact id is read as a build of a library (ADR 0052). */
object CrossBuildSuite extends SimpleIOSuite {

  pureTest("the base is the name without the platform's and the Scala version's suffix") {
    expect.all(
      CrossBuild.baseOf("cats-core_3") == Some("cats-core"),
      CrossBuild.baseOf("cats-core_2.13") == Some("cats-core"),
      CrossBuild.baseOf("cats-core_sjs1_3") == Some("cats-core"),
      CrossBuild.baseOf("cats-core_sjs1_2.13") == Some("cats-core"),
      CrossBuild.baseOf("cats-core_native0.5_3") == Some("cats-core"),
      // A compiler plugin, published for each full compiler version.
      CrossBuild.baseOf("kind-projector_2.13.12") == Some("kind-projector"),
      // An underscore of its own is part of the name.
      CrossBuild.baseOf("my_lib_3") == Some("my_lib")
    )
  }

  pureTest("an artifact with no Scala suffix is nobody's build") {
    expect.all(
      CrossBuild.baseOf("guava") == None,
      CrossBuild.baseOf("commons-lang3") == None,
      CrossBuild.baseOf("netty-transport-native-epoll") == None,
      // A platform with no Scala version after it is not the convention.
      CrossBuild.baseOf("thing_sjs1") == None
    )
  }

  pureTest("the builds of a library are the artifacts of its base, not of a longer name") {
    val listed = List(
      "cats-core_3",
      "cats-core_2.13",
      "cats-core_sjs1_3",
      "cats-core-laws_3",
      "cats-core",
      "cats-core_3"
    )
    expect.same(
      List("cats-core_2.13", "cats-core_3", "cats-core_sjs1_3"),
      CrossBuild.buildsOf("cats-core", listed)
    )
  }
}
