// Formatting and linting, driven by the `formatAll` alias in build.sbt.
//
// Both plugins are the sbt 2 builds (`_sbt2_3`); the sbt 1 artifacts do not load here.
addSbtPlugin("org.scalameta" % "sbt-scalafmt" % "2.6.2")
addSbtPlugin("ch.epfl.scala" % "sbt-scalafix" % "0.14.10")

// Packaging for `modules/cli`: `cli/stage` lays out bin/horizon + lib/*.jar, which the
// Dockerfile copies into the runtime image. Only JavaAppPackaging is used — the image
// itself is a checked-in Dockerfile, not the plugin's DockerPlugin.
addSbtPlugin("com.github.sbt" % "sbt-native-packager" % "1.13.0")

// Code generation for `modules/lsp` and `modules/mcp`: the LSP and MCP wire models and
// Horizon's own operations are Smithy shapes, and jsonrpclib's smithy4s interop serves
// them. The 0.19 line, which jsonrpclib 0.2 is compiled against.
addSbtPlugin("com.disneystreaming.smithy4s" % "smithy4s-sbt-codegen" % "0.19.13")

// The browser extension (ADR 0035) is Scala.js, and `modules/api-queries` is built for
// both platforms so the extension sends the exact query text the api registers.
addSbtPlugin("org.scala-js"       % "sbt-scalajs"              % "1.23.0")
addSbtPlugin("org.portable-scala" % "sbt-scalajs-crossproject" % "1.4.0")
