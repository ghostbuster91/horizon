package horizon.api

import java.time.Instant

import caliban.{CalibanError, GraphQLRequest, GraphQLResponse}
import cats.effect.IO
import cats.syntax.all.*
import fs2.Stream
import weaver.SimpleIOSuite
import zio.{Runtime, Unsafe, ZEnvironment, ZIO}

import horizon.auth.{AuthenticatedSession, UserId}
import horizon.db.{SnapshotKind, Visibility}
import horizon.ingest.{PackageAlias, RepoCoordinates, SnapshotIngest, SnapshotRequest}
import horizon.scip.index.{
  Relationship,
  ScipDocument,
  ScipMetadata,
  ScipOccurrence,
  ScipRange,
  SymbolInformation,
  ToolInfo
}

/** ADR 0051 end to end: one library indexed in one of its builds, consumers on each build,
  * and a bundle that carries its code. Everything goes through ingest and is read back
  * over GraphQL, so the keys ingest wrote are the keys the queries compute.
  */
object PackageAliasApiSuite extends SimpleIOSuite {

  private val Scala3   = "maven/com.example/foo_3"
  private val Scala213 = "maven/com.example/foo_2.13"
  private val Bundle   = "maven/com.example/bundle"

  private def symbol(pkg: String, version: String, descriptors: String): String =
    s"scip-java maven $pkg $version $descriptors"

  private val Foo     = "com/example/Foo#"
  private val Service = "com/example/Service#"

  private def at(line: Int, symbol: String, definition: Boolean = false): ScipOccurrence =
    ScipOccurrence(
      ScipRange(line, 0, line, 3),
      symbol,
      if definition then ScipOccurrence.DefinitionRole else 0,
      None
    )

  private def document(
      path: String,
      occurrences: Vector[ScipOccurrence],
      symbols: Vector[SymbolInformation] = Vector.empty
  ): ScipDocument =
    ScipDocument(
      relativePath = path,
      language = Some("scala"),
      occurrences = occurrences,
      symbols = symbols,
      text = None
    )

  private def request(
      name: String,
      commit: Char,
      kind: SnapshotKind = SnapshotKind.BranchHead,
      ref: String = "refs/heads/main",
      aliases: Vector[PackageAlias] = Vector.empty
  ): SnapshotRequest =
    SnapshotRequest(
      repo = RepoCoordinates("alias-org", name, "main", Visibility.Public),
      commitSha = commit.toString * 40,
      ref = ref,
      kind = kind,
      metadata = ScipMetadata("file:///build/", ToolInfo("scip-java", "0.12.3")),
      aliases = aliases
    )

  private val human = ViewerContext(
    RequestIdentity.Human(AuthenticatedSession(UserId(1L), "octocat", "token", Nil, Instant.MAX)),
    RepoAccess.signedIn(Set.empty)
  )

  private def execute(env: Env, query: String): IO[GraphQLResponse[CalibanError]] =
    IO.fromFuture(IO(Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe.runToFuture(
        GraphQLApi.build(env).flatMap { api =>
          ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
            interpreter
              .provideEnvironment(ZEnvironment(human))
              .executeRequest(GraphQLRequest(query = Some(query)))
          }
        }
      )
    }))

  /** The library's release for Scala 3, a consumer on each Scala version, and one of a
    * bundle. `libraryAliases` is what the library's upload states.
    */
  private def fixture(name: String, libraryAliases: Vector[PackageAlias]): IO[ApiHarness] = {
    val harness = ApiHarness.create(name)
    val impl    = "scip-java maven . . com/acme/Impl#"
    harness.withEnv { env =>
      val ingest = SnapshotIngest.instance(env.resources.pool, harness.objects)
      List(
        request("library", '1', SnapshotKind.Release, "refs/tags/v1.0.0", libraryAliases) ->
          Vector(
            document(
              "src/Foo.scala",
              Vector(
                at(1, symbol(Scala3, "1.0.0", Foo), definition = true),
                at(5, symbol(Scala3, "1.0.0", Service), definition = true)
              )
            )
          ),
        request("on-scala3", '2') ->
          Vector(
            document(
              "src/UsesFoo.scala",
              Vector(at(1, symbol(Scala3, "1.0.0", Foo)), at(2, symbol(Scala3, "1.0.0", Foo)))
            )
          ),
        request("on-scala213", '3') ->
          Vector(
            document(
              "src/AlsoUsesFoo.scala",
              Vector(at(1, symbol(Scala213, "1.0.0", Foo)), at(4, impl, definition = true)),
              Vector(
                SymbolInformation(
                  symbol = impl,
                  kindNum = 0,
                  displayName = Some("Impl"),
                  documentation = Vector.empty,
                  signature = None,
                  enclosingSymbol = None,
                  relationships = Vector(
                    Relationship(
                      symbol = symbol(Scala213, "1.0.0", Service),
                      isReference = false,
                      isImplementation = true,
                      isTypeDefinition = false,
                      isDefinition = false
                    )
                  )
                )
              )
            )
          ),
        request("on-bundle", '4') ->
          Vector(document("src/FromBundle.scala", Vector(at(1, symbol(Bundle, "7.0.0", Foo)))))
      ).traverse_((snapshot, documents) => ingest.run(snapshot, Stream.emits(documents)))
        .as(harness)
    }
  }

  private val navigation: String =
    s"""{
       |  references: symbol(text: "${symbol(Scala3, "1.0.0", Foo)}") {
       |    references(scope: GLOBAL, first: 10) {
       |      totalCount
       |      groups { repoName path count }
       |      nodes { repoName path }
       |    }
       |  }
       |  other: symbol(text: "${symbol(Scala213, "1.0.0", Foo)}") {
       |    resolution
       |    definition { repoName path }
       |    references(scope: GLOBAL, first: 10) { totalCount }
       |  }
       |  service: symbol(text: "${symbol(Scala3, "1.0.0", Service)}") {
       |    implementations(first: 10) { nodes { repoName path } }
       |  }
       |  bundled: symbol(text: "${symbol(Bundle, "7.0.0", Foo)}") {
       |    resolution
       |    definition { repoName path }
       |  }
       |}""".stripMargin

  private def part(response: GraphQLResponse[CalibanError], alias: String): String = {
    val text  = response.data.toString
    val start = text.indexOf(s"\"$alias\"")
    val next  = List("\"other\"", "\"service\"", "\"bundled\"")
      .map(text.indexOf(_, start + 1))
      .filter(_ > start)
      .minOption
      .getOrElse(text.length)
    text.substring(start, next)
  }

  test("without an alias, another build's consumers and implementors are not joined") {
    for {
      harness  <- fixture("api_alias_none", Vector.empty)
      response <- harness.withEnv(execute(_, navigation))
    } yield {
      val references = part(response, "references")
      expect(response.errors.isEmpty, response.errors.toString) and
        expect(references.contains("\"totalCount\":2"), references) and
        expect(!references.contains("AlsoUsesFoo.scala"), references) and
        expect(part(response, "other").contains("\"definition\":null"), part(response, "other")) and
        expect(
          !part(response, "service").contains("AlsoUsesFoo.scala"),
          part(response, "service")
        ) and
        expect(part(response, "bundled").contains("\"definition\":null"), part(response, "bundled"))
    }
  }

  test("an alias joins references and implementations, and answers definitions approximately") {
    for {
      harness  <- fixture("api_alias_stated", Vector(PackageAlias(Scala3, Scala213)))
      response <- harness.withEnv(execute(_, navigation))
    } yield {
      val references = part(response, "references")
      val other      = part(response, "other")
      val service    = part(response, "service")
      expect(response.errors.isEmpty, response.errors.toString) and
        // Both consumers, whichever build each compiled against.
        expect(references.contains("\"totalCount\":3"), references) and
        expect(references.contains("UsesFoo.scala"), references) and
        expect(references.contains("AlsoUsesFoo.scala"), references) and
        // And the same from the other name.
        expect(other.contains("\"totalCount\":3"), other) and
        // The build that is not indexed lands in the one that is, and says so.
        expect(other.contains("\"resolution\":\"APPROXIMATE\""), other) and
        expect(other.contains("src/Foo.scala"), other) and
        // An implementor compiled against 2.13 implements the trait `foo_3` defines.
        expect(service.contains("AlsoUsesFoo.scala"), service) and
        // An alias is a pair of names: the bundle is not one of them.
        expect(part(response, "bundled").contains("\"definition\":null"))
    }
  }

  /** A class of a leaf repository, defined at `line` and implementing `parent`. */
  private def implementor(
      line: Int,
      name: String,
      parent: String
  ): (ScipOccurrence, SymbolInformation) = {
    val text = s"scip-java maven . . com/acme/$name#"
    at(line, text, definition = true) -> SymbolInformation(
      symbol = text,
      kindNum = 0,
      displayName = Some(name),
      documentation = Vector.empty,
      signature = None,
      enclosingSymbol = None,
      relationships = Vector(
        Relationship(
          symbol = parent,
          isReference = false,
          isImplementation = true,
          isTypeDefinition = false,
          isDefinition = false
        )
      )
    )
  }

  test("the implementations walk follows a hierarchy through every name on the way") {
    // `Service` is defined as `foo_3`'s. One repository implements `foo_2.13`'s, and a
    // class of its own extends that implementor; another implements the bundle's, which
    // is `foo_3` under a third name. Asked from either end, the walk passes the defining
    // name in the middle, and goes down a level from what it finds.
    val harness = ApiHarness.create("api_alias_walk")
    val names   = Vector(
      PackageAlias(Scala3, Scala213),
      PackageAlias(Bundle, Scala3, Some(("7.0.0", "1.0.0")))
    )
    val (impl, implInfo)                    = implementor(4, "Impl", symbol(Scala213, "1.0.0", Service))
    val (deep, deepInfo)                    = implementor(8, "Deep", "scip-java maven . . com/acme/Impl#")
    val (bundled, bundledInfo)              = implementor(4, "Bundled", symbol(Bundle, "7.0.0", Service))
    def implementations(of: String): String =
      s"""{ symbol(text: "$of") { implementations(first: 10) { nodes { repoName path } } } }"""
    harness
      .withEnv { env =>
        val ingest = SnapshotIngest.instance(env.resources.pool, harness.objects)
        List(
          request("library", '1', SnapshotKind.Release, "refs/tags/v1.0.0", names) ->
            Vector(
              document(
                "src/Service.scala",
                Vector(at(1, symbol(Scala3, "1.0.0", Service), definition = true))
              )
            ),
          request("on-scala213", '2') ->
            Vector(
              document(
                "src/Impl.scala",
                Vector(at(1, symbol(Scala213, "1.0.0", Service)), impl),
                Vector(implInfo)
              ),
              document("src/Deep.scala", Vector(deep), Vector(deepInfo))
            ),
          request("on-bundle", '3') ->
            Vector(
              document(
                "src/Bundled.scala",
                Vector(at(1, symbol(Bundle, "7.0.0", Service)), bundled),
                Vector(bundledInfo)
              )
            )
        ).traverse_((snapshot, documents) => ingest.run(snapshot, Stream.emits(documents))) *>
          List(Scala3 -> "1.0.0", Scala213 -> "1.0.0", Bundle -> "7.0.0").traverse { (pkg, version) =>
            execute(env, implementations(symbol(pkg, version, Service)))
          }
      }
      .map { responses =>
        responses
          .map { response =>
            val found = response.data.toString
            expect(response.errors.isEmpty, response.errors.toString) and
              expect(found.contains("src/Impl.scala"), found) and
              expect(found.contains("src/Deep.scala"), found) and
              expect(found.contains("src/Bundled.scala"), found) and
              expect(!found.contains("src/Service.scala"), found)
          }
          .reduce(_ and _)
      }
  }

  test("a copy stated with its versions lands exactly, and joins as an alias does") {
    val copy = PackageAlias(Bundle, Scala3, Some(("7.0.0", "1.0.0")))
    for {
      harness  <- fixture("api_alias_copy", Vector(copy))
      response <- harness.withEnv(execute(_, navigation))
      copies   <- IO(
                  harness.database.withConnection { connection =>
                    import horizon.db.Jdbc.*
                    connection.query(
                      "SELECT name_a, version_a, name_b, version_b FROM package_copy"
                    )(r => (r.getString(1), r.getString(2), r.getString(3), r.getString(4)))
                  }
                )
    } yield {
      val bundled    = part(response, "bundled")
      val references = part(response, "references")
      expect(response.errors.isEmpty, response.errors.toString) and
        expect(copies == Vector((Bundle, "7.0.0", Scala3, "1.0.0")), copies.toString) and
        expect(bundled.contains("\"resolution\":\"EXACT\""), bundled) and
        expect(bundled.contains("src/Foo.scala"), bundled) and
        // The bundle's consumer is one of the library's references.
        expect(references.contains("\"totalCount\":3"), references) and
        expect(references.contains("FromBundle.scala"), references)
    }
  }
}
