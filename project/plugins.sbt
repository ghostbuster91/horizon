// Formatting and linting, driven by the `formatAll` alias in build.sbt.
//
// Both plugins are the sbt 2 builds (`_sbt2_3`); the sbt 1 artifacts do not load here.
addSbtPlugin("org.scalameta" % "sbt-scalafmt" % "2.6.2")
addSbtPlugin("ch.epfl.scala" % "sbt-scalafix" % "0.14.10")

// Packaging for `modules/cli`: `cli/stage` lays out bin/horizon + lib/*.jar, which the
// Dockerfile copies into the runtime image. Only JavaAppPackaging is used — the image
// itself is a checked-in Dockerfile, not the plugin's DockerPlugin.
addSbtPlugin("com.github.sbt" % "sbt-native-packager" % "1.13.0")
