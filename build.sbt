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
  .aggregate(scip, scipIndex, db)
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

// The streaming reader for aggregated `index.scip` files (notes §1, §6).
//
// Depends on the fork's own published bindings rather than vendoring scip.proto or
// hand-rolling field numbers: the typed range messages and `Signature` are fork
// extensions (notes §6, §14), so matching them by hand would be a guess we could only
// check against the bytes we happen to have. A version bump here is how an indexer
// schema change arrives.
//
// protobuf-java is declared explicitly because this module uses `CodedInputStream`
// directly, not only through generated code. The version must not be *lowered* below the
// one the bindings were generated against — protobuf 4 gencode checks the runtime version
// at class load and fails hard.
lazy val scipIndex = (project in file("modules/scip-index"))
  .settings(
    name := "horizon-scip-index",
    javacOptions ++= Seq("--release", "21"),
    libraryDependencies ++= Seq(
      "org.scip-code"       % "scip-java-bindings" % "0.10.0",
      "com.google.protobuf" % "protobuf-java"      % "4.34.2",
      munit
    )
  )

// The Postgres schema: the migrations, and nothing that runs queries.
//
// No pool, no query library, no effect type — those belong to the api and worker modules,
// and the DDL does not depend on which way they go. Flyway needs its postgres plugin as a
// separate artifact since Flyway 10, and the JDBC driver at runtime to do anything at all.
//
// The tests boot a real Postgres 16 from the nix devShell (see flake.nix): the schema is
// the thing under test, so there is nothing useful to mock. `modules/scip` is a test
// dependency because the digests that go into `symbol` are produced there, and the column
// width is only meaningful if the producer agrees with it.
lazy val db = (project in file("modules/db"))
  .dependsOn(scip % "test->compile")
  .settings(
    name := "horizon-db",
    // The test JVM must be able to exit, because that is what stops the Postgres cluster
    // the harness boots. Unforked, tests run inside the long-lived sbt server, whose JVM
    // never exits — so the shutdown hook never fires and every `sbt test` leaves a
    // database server running. (TestPostgres also sweeps clusters abandoned by a hard
    // kill, but relying on that for the normal path would mean a server per test run.)
    Test / fork := true,
    libraryDependencies ++= Seq(
      "org.flywaydb"   % "flyway-core"                % "13.13.0",
      "org.flywaydb"   % "flyway-database-postgresql" % "13.13.0",
      "org.postgresql" % "postgresql"                 % "42.7.15",
      munit
    )
  )
