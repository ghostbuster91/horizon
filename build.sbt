ThisBuild / organization := "io.github.ghostbuster91"
ThisBuild / version      := sys.env.getOrElse("HORIZON_VERSION", "0.1.0-SNAPSHOT").stripPrefix("v")
ThisBuild / scalaVersion := "3.9.0"

ThisBuild / scalacOptions ++= Seq(
  "-deprecation",
  "-feature",
  "-unchecked",
  "-Werror",
  "-Wunused:all",
  "-Wvalue-discard",
  "-Wimplausible-patterns"
)

lazy val munit = "org.scalameta" %% "munit" % "1.3.6" % Test

lazy val root = (project in file("."))
  .aggregate(scip)
  .settings(
    name           := "horizon",
    publish / skip := true
  )

// The SCIP wire vocabulary: symbol strings, descriptors, package coordinates and the
// two hash keys everything else joins on. Deliberately dependency-free — it is pure
// string and byte work, and keeping it that way lets the ingest worker, the API and
// future tooling all share it without dragging in a database or a protobuf runtime.
lazy val scip = (project in file("modules/scip"))
  .settings(
    name := "horizon-scip",
    javacOptions ++= Seq("--release", "21"),
    libraryDependencies += munit
  )
