ThisBuild / organization := "io.github.ghostbuster91"
ThisBuild / version      := sys.env.getOrElse("HORIZON_VERSION", "0.1.0-SNAPSHOT").stripPrefix("v")
ThisBuild / scalaVersion := "3.9.0"

ThisBuild / testFrameworks += TestFramework("weaver.framework.CatsEffect")

// scalafix reads the compiler's semanticdb output; RemoveUnused also needs -Wunused, which
// the options below already set.
ThisBuild / semanticdbEnabled := true

// Nothing here is published with docs, and `cli/stage` would otherwise run scaladoc over
// every module it depends on just to discard the result.
ThisBuild / Compile / packageDoc / publishArtifact := false

// The one command to run before committing: format the build, format the sources, then let
// scalafix drop the unused imports that accumulate while working.
addCommandAlias("formatAll", "scalafmtSbt; scalafmtAll; scalafixAll")

ThisBuild / scalacOptions ++= Seq(
  "-deprecation",
  "-feature",
  "-unchecked",
  // Braces, not significant indentation — and enforced by the compiler rather than
  // remembered, so the style cannot drift back one file at a time. The conversion itself
  // was done by scalac: `-rewrite -no-indent` rewrites the sources in place.
  "-no-indent",
  "-Werror",
  "-Wunused:all",
  "-Wvalue-discard",
  "-Wnonunit-statement",
  "-Wimplausible-patterns"
)

// Weaver for tests: suites are values, expectations are values, and effectful suites get a
// shared `Resource` without a fixture protocol — which is what the database and ingest
// suites need, since booting a Postgres cluster per test would cost more than the
// assertions do.
lazy val weaver = "org.typelevel" %% "weaver-cats" % "0.13.1" % Test

// scodec for binary formats. scodec-bits alone in modules/scip, which stays otherwise
// dependency-free: it is a single jar with no transitive dependencies, and `ByteVector`
// is what makes the digest pre-images readable as values rather than as a sequence of
// writes into a mutable buffer.
lazy val scodecBits = "org.scodec" %% "scodec-bits" % "1.2.5"
lazy val scodecCore = "org.scodec" %% "scodec-core" % "2.3.3"

// cats-effect and Skunk, chosen for the query layer; see modules/db.
// fs2 for the index reader: reading a file is a stream, and the stream is what removes the
// cursor state a pull-based reader needs. cats-effect comes with it.
lazy val fs2Version: String        = "3.16.0"
lazy val catsEffectVersion: String = "3.7.1"

lazy val skunkVersion = "1.0.0"

// Config for the worker role's `Main` (spec §4): env vars, parsed and accumulated as
// values rather than read with `sys.env` one at a time, so a missing/invalid var fails
// loudly at startup with every problem at once instead of one `NoSuchElementException`
// at a time deep in whatever used it first.
lazy val ciris   = "is.cir"        %% "ciris"           % "3.15.2"
lazy val logback = "ch.qos.logback" % "logback-classic" % "1.5.38"

lazy val root = (project in file("."))
  .aggregate(
    scip,
    scipIndex,
    db,
    occurrenceBlob,
    objectStore,
    telemetry,
    ingest,
    resolution,
    auth,
    apiQueriesJVM,
    apiQueriesJS,
    apiClient,
    api,
    lsp,
    mcp,
    cli,
    browserExtension,
    adminPanel,
    codeViewer
  )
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
    libraryDependencies ++= Seq(scodecBits, weaver)
  )

// What both server roles log with and trace through (ADR 0032): a fiber-scoped log
// context copied into SLF4J's MDC at each call, request correlation ids, and otel4s's
// `Tracer`/`Meter` — at the version Skunk 1.0 reports its statements through, so the two
// share one context — backed by the OpenTelemetry Java SDK when enabled. slf4j-api alone:
// the binding (logback) is the binary's choice, made in `db`.
lazy val otel4sVersion        = "0.16.0"
lazy val openTelemetryVersion = "1.61.0"
lazy val otel4sTestkit        = "org.typelevel" %% "otel4s-oteljava-testkit" % otel4sVersion % Test

lazy val telemetry = (project in file("modules/telemetry"))
  .settings(
    name := "horizon-telemetry",
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-effect"                    % catsEffectVersion,
      "org.typelevel" %% "otel4s-oteljava"                % otel4sVersion,
      "org.typelevel" %% "otel4s-instrumentation-metrics" % otel4sVersion,
      // OTLP export over the JDK's own HTTP client, not the default OkHttp sender, which
      // would bring OkHttp, Okio and the Kotlin standard library along for one POST.
      ("io.opentelemetry" % "opentelemetry-exporter-otlp" % openTelemetryVersion)
        .excludeAll(ExclusionRule("io.opentelemetry", "opentelemetry-exporter-sender-okhttp")),
      "io.opentelemetry" % "opentelemetry-exporter-sender-jdk" % openTelemetryVersion,
      "org.slf4j"        % "slf4j-api"                         % "2.0.17",
      scodecBits,
      logback % Test,
      otel4sTestkit,
      weaver
    )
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
//
// `scip` for one thing: reading the name a symbol selects, which is how the reader turns
// scalac's backwards range for a right-associative call back into the operator's span
// (notes §6).
lazy val scipIndex = (project in file("modules/scip-index"))
  .dependsOn(scip)
  .settings(
    name := "horizon-scip-index",
    javacOptions ++= Seq("--release", "21"),
    libraryDependencies ++= Seq(
      "org.typelevel"      %% "cats-effect"        % catsEffectVersion,
      "co.fs2"             %% "fs2-core"           % fs2Version,
      "org.scip-code"       % "scip-java-bindings" % "0.10.0",
      "com.google.protobuf" % "protobuf-java"      % "4.34.2",
      weaver
    )
  )

lazy val jgitVersion = "7.8.1.202611041320-r"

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
  .dependsOn(scip)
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
      // Skunk speaks the Postgres wire protocol itself, so it does not replace the JDBC
      // driver above: Flyway needs JDBC, runtime queries use Skunk. Two ways into the same
      // database, each where it is the only option.
      "org.tpolecat" %% "skunk-core" % skunkVersion,
      // RDS IAM authentication (`DbPasswords`): `RdsUtilities` signs a connection token
      // locally. The rest of the RDS client is unused.
      "software.amazon.awssdk" % "rds" % "2.59.8",
      // `DbConfig.fromEnv`: the three roles that reach Postgres (api, worker, the admin
      // commands) read the same `HORIZON_DB_*` variables, so they are read in one place.
      ciris,
      logback,
      weaver
    )
  )

// Tier 2 of spec §3: a document's occurrences, re-encoded against a per-document symbol
// dictionary and zstd-compressed.
//
// Its own module rather than part of scip-index, because the two formats have opposite
// obligations: the reader must accept whatever the indexer emits, while this is *our*
// persisted format and changing it is a migration. Depends on scip-index for the shape of
// an occurrence and on scip for telling a `local N` apart from a global symbol.
//
// The body is a scodec codec rather than hand-rolled byte writes: one description for
// both directions, and a corrupt blob fails inside the codec instead of inside a loop.
// The `test->test` edge is for the real aggregated index committed under scip-index's test
// resources: this format's whole job is to survive a round trip of what the indexer
// actually emits, and a second copy of that fixture would be 97 KB of guaranteed drift.
lazy val occurrenceBlob = (project in file("modules/occurrence-blob"))
  .dependsOn(scip, scipIndex % "compile->compile;test->test")
  .settings(
    name := "horizon-occurrence-blob",
    libraryDependencies ++= Seq(
      "com.github.luben" % "zstd-jni" % "1.5.7-29",
      scodecCore,
      weaver
    )
  )

// Object storage: occurrence blobs and the raw uploaded indexes (spec §3).
//
// The AWS SDK v2, and nothing else: every self-hosted store worth running speaks S3, so
// one client covers AWS, Garage and SeaweedFS, and the only settings that change are the
// endpoint and path-style addressing. Its *synchronous* client, driven from `IO.blocking`
// like JGit and Flyway are — the async one would add Netty and a reactive-streams bridge
// in exchange for parallelism the blocking pool already gives us.
//
// The tests run against a real Garage, booted from the nix devShell exactly as the schema
// tests boot Postgres. Spec §3 said MinIO; nixpkgs now refuses to build it, marked
// insecure with unfixed CVEs and abandoned upstream. That is also why there is no
// in-process S3 mock here: the two things most likely to be wrong are SigV4 presigning
// and how a non-AWS server answers, and a mock has an opinion on neither.
lazy val objectStore = (project in file("modules/object-store"))
  .settings(
    name := "horizon-object-store",
    // Same reason as modules/db: the Garage process is stopped by a shutdown hook, and in
    // the unforked sbt server JVM that hook never runs.
    Test / fork := true,
    libraryDependencies ++= Seq(
      "software.amazon.awssdk" % "s3"          % "2.59.8",
      "org.typelevel"         %% "cats-effect" % catsEffectVersion,
      // `S3Config.fromEnv`, shared by the api and worker roles.
      ciris,
      // fs2-io for `readInputStream`: a raw index is hundreds of megabytes and must never
      // become a ByteVector.
      "co.fs2" %% "fs2-io" % fs2Version,
      scodecBits,
      weaver
    )
  )

// Ingest: an aggregated index becomes a snapshot (spec §4).
//
// Where the preceding modules meet — symbol keys, the streaming reader, the blob format,
// object storage and the schema.
//
// The `test->test` edge on object-store is for the in-memory `ObjectStore`: ingest's own
// tests assert what the write path *records*, which does not need a bucket, and keeping
// that double next to the interface it implements is what stops the two drifting.
lazy val ingest = (project in file("modules/ingest"))
  .dependsOn(
    scip,
    scipIndex % "compile->compile;test->test",
    occurrenceBlob,
    objectStore % "compile->compile;test->test",
    db          % "compile->compile;test->test",
    telemetry
  )
  .settings(
    name := "horizon-ingest",
    // The worker role's binary (spec §4) — the only runnable entrypoint so far, hence
    // unambiguous without picking among multiple `IOApp`s.
    Compile / mainClass := Some("horizon.ingest.Main"),
    // Inherited from db's tests: they boot a Postgres cluster whose shutdown hook only
    // runs if the JVM exits.
    Test / fork := true,
    libraryDependencies ++= Seq(
      "org.tpolecat" %% "skunk-core" % skunkVersion,
      ciris,
      logback,
      scodecBits,
      otel4sTestkit,
      weaver
    )
  )

// Symbol resolution: spec §2's "where is this defined?" algorithm — local, then the
// sentinel stop, then exact `symbol_hash`, then the approximate `symbol_key` fallback,
// then the caller's ACL check. Pure logic over the existing schema: no migration, no new
// table, just the queries spec §2 already specifies in prose.
//
// Not yet consumed by anything — the GraphQL API module (spec §6, not yet built) is the
// eventual caller. `scip` is for `RepoId`, which step 5's ACL seam and every resolved
// definition need; `db` for the schema's ids, codecs and enums. The `test->test` edge on
// `db` reuses its Postgres harness (`TestPostgres`, `Rows`) rather than a second one here:
// this module's queries are themselves the thing under test, same reasoning as `db`'s own
// suite.
lazy val resolution = (project in file("modules/resolution"))
  .dependsOn(scip, db % "compile->compile;test->test")
  .settings(
    name := "horizon-resolution",
    // Reuses `db`'s throwaway Postgres cluster, whose shutdown hook needs a real JVM exit.
    Test / fork := true,
    libraryDependencies ++= Seq(
      "org.tpolecat" %% "skunk-core" % skunkVersion,
      weaver
    )
  )

// http4s version for the auth module's GHE clients (OAuth token exchange, viewer lookup,
// JWKS fetch). Pinned to the 0.23 series, not a 1.0 milestone: CLAUDE.md forbids unstable
// dependency versions, and 0.23 is the maintained stable line.
lazy val http4sVersion = "0.23.30"
lazy val circeVersion  = "0.14.15"

// Auth: spec §5 — GHE OAuth + server-side sessions for humans, GHE Actions OIDC (plus a
// scoped-token fallback) for CI uploads. Pure logic and SQL over its own tables, like
// `resolution`: not yet wired to an HTTP layer, because there isn't one yet (spec §4's
// `api` role doesn't exist as a runnable `Main` any more than the GraphQL schema does).
// Deliberately does *not* implement spec §5's "resolve the viewer's accessible-repo set"
// ACL mirroring — that is per-query filtering with nowhere to plug in until the API
// module's queries exist to filter, so it waits for that module rather than being built
// speculatively here.
//
// `db % "compile->compile;test->test"` for the same reason as `resolution`: this reuses
// `TestPostgres` rather than a second Postgres harness, because its own tables are the
// thing under test, same as `db`'s own suite.
lazy val auth = (project in file("modules/auth"))
  .dependsOn(scip, db % "compile->compile;test->test")
  .settings(
    name := "horizon-auth",
    // Inherited from db's tests: they boot a Postgres cluster whose shutdown hook only
    // runs if the JVM exits.
    Test / fork := true,
    libraryDependencies ++= Seq(
      "org.tpolecat"  %% "skunk-core"  % skunkVersion,
      "org.typelevel" %% "cats-effect" % catsEffectVersion,
      "co.fs2"        %% "fs2-core"    % fs2Version,
      // The two GHE HTTP surfaces (OAuth token exchange, `/user`, JWKS) — ember needs no
      // extra runtime beyond cats-effect/fs2, unlike blaze or the async-http-client
      // backend, which is why it's the client of choice here same as everywhere else in
      // this build that talks a wire protocol from `IO.blocking` or fs2 directly.
      "org.http4s" %% "http4s-ember-client" % http4sVersion,
      "org.http4s" %% "http4s-circe"        % http4sVersion,
      "io.circe"   %% "circe-generic"       % circeVersion,
      "io.circe"   %% "circe-parser"        % circeVersion,
      // JWT/JWKS verification for GHE Actions OIDC tokens (spec §5) — hand-rolling JWS
      // signature verification is not a place to save a dependency.
      "com.nimbusds" % "nimbus-jose-jwt" % "10.10",
      // Argon2id for the fallback scoped upload tokens (spec §5 says Argon2 explicitly).
      // The BouncyCastle provider is pure JVM with no native binding to build or bundle,
      // unlike the usual argon2-jvm wrapper, which matters for a sandboxed test/CI image.
      "org.bouncycastle" % "bcprov-jdk18on" % "1.87",
      // The session cipher's master key (ADR 0024): `GenerateDataKey` and `Decrypt`, a
      // handful of times in a process's life. The version is the one `db` and
      // `object-store` already pin for `rds` and `s3`.
      "software.amazon.awssdk" % "kms" % "2.59.8",
      // `SessionCipherConfig.fromEnv`, read by the api role and the `session-key` commands.
      ciris,
      scodecBits,
      // The sealed-box layout, as a codec.
      scodecCore,
      // `AwsKmsWrappingSuite` points the real SDK client at a KMS it serves itself.
      "org.http4s" %% "http4s-ember-server" % http4sVersion % Test,
      "org.http4s" %% "http4s-dsl"          % http4sVersion % Test,
      weaver
    )
  )

// Caliban version, pinned once: the GraphQL schema (api), its http4s binding, and the
// zio-query version `ZQuery`'s batched `DataSource`s are built against all come from the
// same release line, and caliban-http4s pulls in zio-interop-cats and caliban-cats at a
// matching version transitively — declaring them again here would just be a second place
// for that pin to drift.
lazy val calibanVersion = "3.2.1"

// The GraphQL API (spec §6): Caliban for its ZQuery-based batching and built-in
// complexity/depth analysis and persisted-query support (Sangria would mean hand-rolling
// all three). Depends on every read model it serves rather than inventing its own: `db`
// for the schema's ids/codecs, `resolution` for "where is this defined", `auth` for
// sessions and GHE Actions OIDC, `objectStore`/`occurrenceBlob` for tier 2 and file
// contents (ADR 0014), `ingest` for the control plane this module puts a GraphQL face on
// (`IndexUploads`, `IngestJobs`).
//
// Caliban's core is ZIO; everything else in this codebase is cats-effect `IO`. Rather than
// pushing ZIO through the modules above, the boundary is kept at the edge: resolvers bridge
// a cats-effect call into `Task` with one helper (`horizon.api.Bridge`), and the only ZIO
// environment the schema itself carries is `ViewerContext` — who is asking, extracted from
// the incoming request by `caliban.Http4sAdapter.provideSomeLayerFromRequest` — so the
// server can still run on `http4s-ember-server` under `Task` without turning the database
// pool or object store into ZIO services.
lazy val api = (project in file("modules/api"))
  .dependsOn(
    apiQueriesJVM,
    scip,
    // For its index fixtures, which navigation tests ingest as they are.
    scipIndex % "test->test",
    db        % "compile->compile;test->test",
    resolution,
    auth        % "compile->compile;test->test",
    objectStore % "compile->compile;test->test",
    occurrenceBlob,
    ingest,
    telemetry
  )
  .settings(
    name := "horizon-api",
    // Inherited from db's tests: they boot a Postgres cluster whose shutdown hook only
    // runs if the JVM exits.
    Test / fork         := true,
    Compile / mainClass := Some("horizon.api.Main"),
    // The admin panel (ADR 0041) is served from the api's own jar: its linked script and
    // its static files, under `horizon/admin/`, which `AdminRoutes` reads at startup.
    Compile / resourceGenerators += Def.task {
      Def.uncached {
        val linked = (adminPanel / Compile / fullLinkJSOutput).value
        val web    = (adminPanel / Compile / resourceDirectory).value
        val out    = (Compile / resourceManaged).value / "horizon" / "admin"
        IO.delete(out)
        IO.copyDirectory(web, out)
        IO.copyFile(linked / "main.js", out / "admin.js")
        (out ** "*").get().filter(_.isFile)
      }
    }.taskValue,
    // The viewer (ADR 0047) likewise, under `horizon/viewer/`, which `ViewerRoutes` reads.
    Compile / resourceGenerators += Def.task {
      Def.uncached {
        val linked = (codeViewer / Compile / fullLinkJSOutput).value
        val web    = (codeViewer / Compile / resourceDirectory).value
        val out    = (Compile / resourceManaged).value / "horizon" / "viewer"
        IO.delete(out)
        IO.copyDirectory(web, out)
        IO.copyFile(linked / "main.js", out / "viewer.js")
        (out ** "*").get().filter(_.isFile)
      }
    }.taskValue,
    libraryDependencies ++= Seq(
      "com.github.ghostdogpr" %% "caliban"             % calibanVersion,
      "com.github.ghostdogpr" %% "caliban-http4s"      % calibanVersion,
      "org.http4s"            %% "http4s-ember-server" % http4sVersion,
      "org.http4s"            %% "http4s-ember-client" % http4sVersion,
      "org.http4s"            %% "http4s-dsl"          % http4sVersion,
      // Pinned to what caliban-http4s 3.2.1 itself depends on (`cellar deps`), so the
      // classes this module imports directly (`zio.query.DataSource`, `ZQuery`) are
      // exactly the ones caliban's own `Schema` instances were compiled against.
      "dev.zio"       %% "zio"         % "2.1.27",
      "dev.zio"       %% "zio-query"   % "0.7.8",
      "org.tpolecat"  %% "skunk-core"  % skunkVersion,
      "org.typelevel" %% "cats-effect" % catsEffectVersion,
      // Linear-time RE2 regex engine for cross-repo `searchText` (ADR 0039): pure JVM,
      // immune to catastrophic backtracking (ReDoS).
      "com.google.re2j" % "re2j" % "1.9",
      ciris,
      weaver,
      // `TestControl`: the rate limiters' tests run on virtual time.
      "org.typelevel" %% "cats-effect-testkit" % catsEffectVersion % Test
    )
  )

// The GraphQL documents the clients send by hash (ADR 0010), in a module of their own
// because both ends need the exact text: `api` registers them as persisted queries and
// checks them against the schema in its tests, `lsp`, `mcp` and the browser extension
// hash and send them. No dependencies, so a client does not pull in the server to know
// its own queries. Built for Scala.js too (ADR 0035), for the extension: the texts are
// shared, the hashing is each platform's own.
lazy val apiQueries = crossProject(JVMPlatform, JSPlatform)
  .crossType(CrossType.Full)
  .in(file("modules/api-queries"))
  .settings(name := "horizon-api-queries")

lazy val apiQueriesJVM = apiQueries.jvm
lazy val apiQueriesJS  = apiQueries.js

// The client side of the GraphQL API that `lsp` and `mcp` share: persisted-query requests
// over ember, the `hzs_` session bearer `horizon login` stores (ADR 0010), and the user's
// own checkout as both read it: its `origin`, its `HEAD` ancestry and the line map from
// a file on disk to the indexed commit, through JGit. No server module, so neither
// client can reach storage around the API's ACL.
lazy val apiClient = (project in file("modules/api-client"))
  .dependsOn(apiQueriesJVM)
  .settings(
    name := "horizon-api-client",
    libraryDependencies ++= Seq(
      "org.eclipse.jgit" % "org.eclipse.jgit"    % jgitVersion,
      "org.http4s"      %% "http4s-ember-client" % http4sVersion,
      "org.http4s"      %% "http4s-circe"        % http4sVersion,
      "io.circe"        %% "circe-parser"        % circeVersion,
      "co.fs2"          %% "fs2-io"              % fs2Version,
      "org.typelevel"   %% "cats-effect"         % catsEffectVersion,
      weaver
    )
  )

// jsonrpclib for both stdio servers (`lsp`, `mcp`): JSON-RPC over fs2, with smithy4s
// interop that serves a Smithy `@jsonRpc` service and stubs the one on the other side.
lazy val jsonrpclibVersion = "0.2.0"

// The language server (ADR 0010, 0012): an LSP over stdin/stdout that answers
// cross-repository navigation from the GraphQL API. A client of the API only — it depends
// on no server module, so it cannot reach storage around the API's ACL. The protocol is
// lsp-smithy's LSP 3.18 model, from which `src/main/smithy` picks the operations Horizon
// answers and the ones it calls on the editor; jsonrpclib serves them. JGit reads the
// workspace's own checkout (its `origin`, its `HEAD` ancestry, its files at a commit).
lazy val lsp = (project in file("modules/lsp"))
  .enablePlugins(Smithy4sCodegenPlugin)
  .dependsOn(apiClient)
  .settings(
    name := "horizon-lsp",
    // Generated code is not held to the hand-written code's warnings.
    Compile / scalacOptions += "-Wconf:src=.*src_managed.*:s",
    libraryDependencies ++= Seq(
      "io.github.simple-scala-tooling" % "lsp-smithy-definitions" % "0.3.0"           % Smithy4s,
      "tech.neander"                   % "jsonrpclib-smithy"      % jsonrpclibVersion % Smithy4s,
      "com.disneystreaming.smithy4s"  %% "smithy4s-core"          % smithy4sVersion.value,
      "tech.neander"                  %% "jsonrpclib-fs2"         % jsonrpclibVersion,
      "tech.neander"                  %% "jsonrpclib-smithy4s"    % jsonrpclibVersion,
      "org.http4s"                    %% "http4s-ember-client"    % http4sVersion,
      "org.http4s"                    %% "http4s-circe"           % http4sVersion,
      "io.circe"                      %% "circe-parser"           % circeVersion,
      "co.fs2"                        %% "fs2-io"                 % fs2Version,
      "org.typelevel"                 %% "cats-effect"            % catsEffectVersion,
      weaver
    )
  )

// The MCP server (ADR 0011): Horizon's navigation as tools for coding agents, over
// stdin/stdout. Like `lsp`, a client of the GraphQL API only. The MCP wire model and the
// tools are Smithy shapes (src/main/smithy, the MCP model vendored from
// polyvariant/smithy4s-mcp); `McpServer` derives each tool's JSON Schema from its
// operation's smithy4s schema and serves the result through jsonrpclib.
lazy val mcp = (project in file("modules/mcp"))
  .enablePlugins(Smithy4sCodegenPlugin)
  .dependsOn(apiClient)
  .settings(
    name := "horizon-mcp",
    // Generated code is not held to the hand-written code's warnings.
    Compile / scalacOptions += "-Wconf:src=.*src_managed.*:s",
    libraryDependencies ++= Seq(
      "com.disneystreaming.smithy4s" %% "smithy4s-core"       % smithy4sVersion.value,
      "com.disneystreaming.smithy4s" %% "smithy4s-json"       % smithy4sVersion.value,
      "tech.neander"                 %% "jsonrpclib-fs2"      % jsonrpclibVersion,
      "tech.neander"                 %% "jsonrpclib-smithy4s" % jsonrpclibVersion,
      "tech.neander"                  % "jsonrpclib-smithy"   % jsonrpclibVersion % Smithy4s,
      "org.http4s"                   %% "http4s-ember-client" % http4sVersion,
      "co.fs2"                       %% "fs2-io"              % fs2Version,
      "org.typelevel"                %% "cats-effect"         % catsEffectVersion,
      weaver
    )
  )

// Unified CLI binary (spec §4, §5, §6): dispatches the two server roles (`api`, `worker`),
// the CI index uploader (`upload`, streaming directly to the presigned PUT URL with automatic
// GitHub Actions OIDC or fallback upload-token auth), and Postgres-backed admin commands
// (`repo register`, `token issue|list|revoke`).
lazy val cli = (project in file("modules/cli"))
  .enablePlugins(JavaAppPackaging)
  .dependsOn(
    api         % "compile->compile;test->test",
    ingest      % "compile->compile;test->test",
    auth        % "compile->compile;test->test",
    db          % "compile->compile;test->test",
    objectStore % "compile->compile;test->test",
    lsp,
    mcp,
    scip
  )
  .settings(
    name                := "horizon-cli",
    Test / fork         := true,
    Compile / mainClass := Some("horizon.cli.Main"),
    // `cli/stage` → target/.../universal/stage/{bin/horizon,lib/}: a real way to run the
    // binary outside sbt; the Docker image takes lib/ and the launcher's classpath.
    executableScriptName := "horizon",
    // twiddles-core 1.0.0 (via Skunk) declares munit as a compile dependency, which drags
    // munit, junit and hamcrest into the shipped classpath. Nothing uses them at runtime.
    excludeDependencies += ExclusionRule("org.scalameta", "munit_3"),
    libraryDependencies ++= Seq(
      "com.monovore"  %% "decline-effect"      % "2.6.2",
      "org.http4s"    %% "http4s-ember-client" % http4sVersion,
      "org.http4s"    %% "http4s-circe"        % http4sVersion,
      "io.circe"      %% "circe-generic"       % circeVersion,
      "io.circe"      %% "circe-parser"        % circeVersion,
      "co.fs2"        %% "fs2-io"              % fs2Version,
      "org.tpolecat"  %% "skunk-core"          % skunkVersion,
      "org.typelevel" %% "cats-effect"         % catsEffectVersion,
      // Resolves a Maven artifact's jars for `horizon indexer` (ADR 0037). Coursier's
      // dependency-free Java interface, not coursier itself, which is a Scala 2.13 library.
      "io.get-coursier" % "interface" % "1.0.31",
      ciris,
      weaver
    )
  )

// The browser extension (ADR 0035): GHE's file view made navigable from Horizon's index.
// Scala.js, linked to one classic script (`NoModule`) because a content script cannot be
// an ES module; the background, the content script and the options page each load it and
// call their own top-level export. A client of the GraphQL API only, like `lsp`.
lazy val packageExtension =
  taskKey[File]("Lays out the browser extension unpacked under target/extension, and zips it")

lazy val browserExtension = (project in file("modules/browser-extension"))
  .enablePlugins(ScalaJSPlugin)
  .dependsOn(apiQueriesJS)
  .settings(
    name                            := "horizon-browser-extension",
    scalaJSUseMainModuleInitializer := false,
    // sbt 2's cache does not key the link on this config: after changing it, relink with
    // a fresh `Global / localCacheDirectory`, or the old link is restored.
    scalaJSLinkerConfig ~= (_.withModuleKind(ModuleKind.NoModule)),
    libraryDependencies ++= Seq(
      "org.scala-js"  %% "scalajs-dom"  % "2.8.1",
      "org.typelevel" %% "cats-effect"  % catsEffectVersion,
      "io.circe"      %% "circe-core"   % circeVersion,
      "io.circe"      %% "circe-parser" % circeVersion,
      "org.typelevel" %% "weaver-cats"  % "0.13.1" % Test
    ),
    // The unpacked directory loads as-is ("Load unpacked" in Chrome, `about:debugging` in
    // Firefox); the zip is what a store or an enterprise policy takes. The manifest's
    // version is the build's, less any `-SNAPSHOT`-style suffix browsers refuse.
    packageExtension := Def.uncached {
      val linked   = (Compile / fullLinkJSOutput).value
      val assets   = (Compile / sourceDirectory).value / "extension"
      val out      = target.value / "extension"
      val zip      = target.value / "horizon-extension.zip"
      val manifest = IO.read(assets / "manifest.json")
      IO.delete(out)
      IO.copyDirectory(assets, out)
      IO.write(
        out / "manifest.json",
        manifest.replace("@VERSION@", version.value.takeWhile(_ != '-'))
      )
      IO.copyFile(linked / "main.js", out / "horizon.js")
      IO.zip(Path.allSubpaths(out), zip, None)
      out
    }
  )

// The admin panel (ADR 0041): the page at `/admin` where an admin approves the libraries
// to index (ADR 0037). Scala.js, linked to one classic script that the api serves from its
// own jar next to the page and its stylesheet (`src/main/resources`), so the panel ships
// with the api and needs nothing else deployed. A client of the GraphQL API only: it sends
// `AdminQueries` by hash, with the browser's session cookie.
lazy val adminPanel = (project in file("modules/admin-panel"))
  .enablePlugins(ScalaJSPlugin)
  .dependsOn(apiQueriesJS)
  .settings(
    name                            := "horizon-admin-panel",
    scalaJSUseMainModuleInitializer := true,
    // sbt-scalajs resolves its linker when it links, outside any `update`; `scn lock-sbt`
    // scans this key so `nix build` has it offline (ADR 0041).
    scalaJSLinkerModules := Seq("org.scala-js" %% "scalajs-linker" % scalaJSVersion),
    libraryDependencies ++= Seq(
      "org.scala-js"  %% "scalajs-dom"  % "2.8.1",
      "org.typelevel" %% "cats-effect"  % catsEffectVersion,
      "io.circe"      %% "circe-core"   % circeVersion,
      "io.circe"      %% "circe-parser" % circeVersion,
      "org.typelevel" %% "weaver-cats"  % "0.13.1" % Test
    )
  )

// Horizon's viewer (ADR 0047): the page at `/view/<owner>/<name>/<commit>/<path>` that
// shows a file as Horizon has it, for the locations no code host has a page for (generated
// sources, Maven artifacts). Built and served as the admin panel is: Scala.js, one classic
// script in the api's jar, a client of the GraphQL API only, sending `BrowserQueries` by
// hash with the browser's session cookie.
lazy val codeViewer = (project in file("modules/code-viewer"))
  .enablePlugins(ScalaJSPlugin)
  .dependsOn(apiQueriesJS)
  .settings(
    name                            := "horizon-code-viewer",
    scalaJSUseMainModuleInitializer := true,
    scalaJSLinkerModules            := Seq("org.scala-js" %% "scalajs-linker" % scalaJSVersion),
    libraryDependencies ++= Seq(
      "org.scala-js"  %% "scalajs-dom"  % "2.8.1",
      "org.typelevel" %% "cats-effect"  % catsEffectVersion,
      "io.circe"      %% "circe-core"   % circeVersion,
      "io.circe"      %% "circe-parser" % circeVersion,
      "org.typelevel" %% "weaver-cats"  % "0.13.1" % Test
    )
  )
