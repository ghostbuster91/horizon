package horizon.cli

import java.time.Instant

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.io.file.{Files, Path}
import fs2.io.net.Network
import io.circe.Decoder
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.{Router, Server}
import org.http4s.{HttpRoutes, Response, Status, Uri}
import scodec.bits.ByteVector
import weaver.IOSuite
import zio.Task
import zio.interop.catz.*

import horizon.api.CrossRepoFixture.*
import horizon.api.CrossRepoIngest.runZio
import horizon.api.http.GraphQLRoutes
import horizon.api.{
  CrossRepoIngest,
  Env,
  GqlSnapshotKind,
  RepoAccess,
  RequestIdentity,
  ViewerContext
}
import horizon.auth.{AuthenticatedSession, UploadTokens, UserId}
import horizon.ingest.{ArtifactIndexing, IngestWorker, MavenArtifact}
import horizon.objects.InMemoryObjectStore

/** ADR 0037 end to end, with the Maven repository and scip-java stood in for: the
  * cross-repository fixture has `billing` built against `mylib 1.1.0`, which nobody
  * indexed. An admin approves `com.acme:mylib`; `horizon indexer`, over real HTTP with its
  * own token, claims that version, uploads an index of it, and the real worker ingests it.
  * `billing`'s reference then resolves exactly, into a repository GHE has never heard of.
  */
object ArtifactIndexerEndToEndSuite extends IOSuite {

  final case class Indexed(env: Env, before: Resolved, taken: Int, commit: String)

  final case class Definition(repoOwner: String, repoName: String, path: String, commitSha: String)
      derives Decoder
  final case class Resolved(resolution: Option[String], definition: Option[Definition])
      derives Decoder

  override type Res = Indexed

  private val admin: ViewerContext = human("octocat")

  private def human(login: String): ViewerContext =
    ViewerContext(
      RequestIdentity.Human(AuthenticatedSession(UserId(1L), login, "token", Nil, Instant.MAX)),
      RepoAccess.signedIn(Set.empty)
    )

  /** Someone whose access is an anonymous caller's: public repositories only. Signed in all
    * the same, because only a signed-in person may send a query that is not a persisted one.
    */
  private val publicOnly: ViewerContext = admin.copy(access = RepoAccess.publicOnly)

  private val artifact = MavenArtifact("com.acme", "mylib")

  /** What `mylib 1.1.0` published, as scip-java would index it: the definitions `billing`
    * references, under the artifact's own coordinates.
    */
  private val oldGreeterJava = SourceFile(
    "com/acme/mylib/Greeter.java",
    """package com.acme.mylib;
      |
      |public class Greeter {
      |  public String greet(String name) {
      |    return "Hi, " + name;
      |  }
      |}
      |""".stripMargin,
    List(
      Mention(2, "Greeter", OldGreeter, isDefinition = true),
      Mention(3, "greet", OldGreet, isDefinition = true)
    )
  )

  private val libraryCall = Mention(4, "greet", OldGreet, isDefinition = false)

  /** A second file of the library, which calls the first: the library's use of itself. */
  private val greetingsJava = SourceFile(
    "com/acme/mylib/Greetings.java",
    """package com.acme.mylib;
      |
      |public class Greetings {
      |  public static String hello() {
      |    return new Greeter().greet("you");
      |  }
      |}
      |""".stripMargin,
    List(
      Mention(
        2,
        "Greetings",
        "scip-java maven maven/com.acme/mylib 1.1.0 com/acme/mylib/Greetings#",
        isDefinition = true
      ),
      Mention(4, "Greeter", OldGreeter, isDefinition = false),
      libraryCall
    )
  )

  private val published = RepoFixture(
    "mylib",
    "0" * 40,
    "refs/tags/1.1.0",
    GqlSnapshotKind.RELEASE,
    List(oldGreeterJava, greetingsJava)
  )

  override def sharedResource: Resource[IO, Indexed] =
    for {
      ingested  <- CrossRepoIngest.resource("cli_artifact_e2e")
      resources <- ingested.harness.resources.map(_.copy(admins = Set("octocat")))
      env        = Env.live(resources)
      mounted   <- Resource.eval(
                   runZio(GraphQLRoutes.build(resources, env, GraphQLRoutes.DefaultApiPath))
                 )
      server  <- serve(Router(s"/${GraphQLRoutes.DefaultApiPath}" -> mounted.graphql))
      http    <- EmberClientBuilder.default[IO].build
      sources <- Files[IO].tempFile
      binary  <- Files[IO].tempFile
      _       <- Resource.eval(
             fs2.Stream.emit("abc").through(Files[IO].writeUtf8(sources)).compile.drain *>
               fs2.Stream.emit("bin").through(Files[IO].writeUtf8(binary)).compile.drain
           )
      indexed <- Resource.eval {
                   val endpoint =
                     Uri.unsafeFromString(
                       s"http://127.0.0.1:${server.address.getPort}/${GraphQLRoutes.DefaultApiPath}"
                     )
                   for {
                     before <- resolve(env)
                     token  <- resources.pool
                                .use(UploadTokens.sql(_).issueForArtifacts("indexer", None))
                                .map(_._2)
                     _      <- resources.pool.use(ArtifactIndexing.sql(_).approve(artifact, "octocat"))
                     indexer = ArtifactIndexer.instance(
                                 ArtifactIndexerApi.instance(
                                   storing(http, ingested.harness.objects),
                                   endpoint,
                                   token
                                 ),
                                 publishing(sources, binary),
                                 building
                               )
                     taken  <- indexer.drain
                     worker  = IngestWorker.instance(resources.pool, ingested.harness.objects, "e2e")
                     _      <- worker.runOnce.iterateWhile(identity)
                     commit <- ArtifactIndexer.commitSha("1.1.0", Some(sources), binary)
                   } yield Indexed(env, before, taken, commit)
                 }
    } yield indexed

  test(
    "a version nobody indexed resolves approximately before, and exactly into the artifact after"
  ) { indexed =>
    resolve(indexed.env).map { after =>
      expect.all(
        indexed.taken == 1,
        indexed.before.resolution == Some("APPROXIMATE"),
        indexed.before.definition.map(_.repoName) == Some("mylib"),
        indexed.before.definition.map(_.repoOwner) == Some(Org),
        after.resolution == Some("EXACT"),
        after.definition == Some(
          Definition("maven:com.acme", "mylib", oldGreeterJava.path, indexed.commit)
        )
      )
    }
  }

  test("the artifact is a repository of its own: internal, and its version is a release") {
    indexed =>
      final case class Snapshot(kind: String, commitSha: String, ref: Option[String])
          derives Decoder
      final case class Repository(visibility: String, snapshot: Option[Snapshot]) derives Decoder
      val query =
        """{ repository(owner: "maven:com.acme", name: "mylib") {
          |    visibility snapshot(revision: "1.1.0") { kind commitSha ref } } }""".stripMargin
      for {
        signedIn <-
          CrossRepoIngest.graphql[Option[Repository]](indexed.env, admin, query, "repository")
        hidden <-
          CrossRepoIngest.graphql[Option[Repository]](indexed.env, publicOnly, query, "repository")
      } yield expect.all(
        signedIn == Some(
          Repository("INTERNAL", Some(Snapshot("RELEASE", indexed.commit, Some("refs/tags/1.1.0"))))
        ),
        hidden.isEmpty
      )
  }

  test("an indexed version is off the admin's list, and its file can be read") { indexed =>
    final case class Artifact(groupId: String, artifactId: String) derives Decoder
    for {
      listed <- CrossRepoIngest.graphql[List[Artifact]](
                  indexed.env,
                  admin,
                  "{ unindexedArtifacts { groupId artifactId } }",
                  "unindexedArtifacts"
                )
      text <- CrossRepoIngest.graphql[Option[String]](
                indexed.env,
                admin,
                s"""{ repository(owner: "maven:com.acme", name: "mylib") {
                   |    snapshot(revision: "1.1.0") {
                   |      document(path: "${oldGreeterJava.path}") { text } } } }""".stripMargin,
                "repository",
                "snapshot",
                "document",
                "text"
              )
    } yield expect.all(
      !listed.contains(Artifact("com.acme", "mylib")),
      text == Some(oldGreeterJava.text)
    )
  }

  test("inside the library, a call leads to its definition, and is one of its references") {
    indexed =>
      final case class Range(startLine: Int, startCharacter: Int) derives Decoder
      final case class Target(repoOwner: String, path: String, range: Range) derives Decoder
      final case class Reference(repoOwner: String, repoName: String, path: String) derives Decoder
      final case class References(totalCount: Int, nodes: List[Reference]) derives Decoder
      val call = greetingsJava.span(libraryCall)
      for {
        // ADR 0038: a release keeps what its files refer to, so navigation goes on from where
        // a jump into the library landed.
        target <- CrossRepoIngest.graphql[List[Target]](
                    indexed.env,
                    admin,
                    s"""{ repository(owner: "maven:com.acme", name: "mylib") {
                       |    snapshot(revision: "1.1.0") {
                       |      document(path: "${greetingsJava.path}") {
                       |        definition(line: ${call.startLine}, character: ${call.startCharacter}) {
                       |          repoOwner path range { startLine startCharacter } } } } } }""".stripMargin,
                    "repository",
                    "snapshot",
                    "document",
                    "definition"
                  )
        references <- CrossRepoIngest.graphql[References](
                        indexed.env,
                        admin,
                        s"""{ symbol(text: "$OldGreet") {
                           |    references(first: 20, scope: GLOBAL) {
                           |      totalCount nodes { repoOwner repoName path } } } }""".stripMargin,
                        "symbol",
                        "references"
                      )
      } yield {
        val greet = oldGreeterJava.span(Mention(3, "greet", OldGreet, isDefinition = true))
        expect.all(
          target == List(
            Target(
              "maven:com.acme",
              oldGreeterJava.path,
              Range(greet.startLine, greet.startCharacter)
            )
          ),
          // The consumer's two calls and billing's one, as before, and now the library's own.
          references.totalCount == 4,
          references.nodes.contains(Reference("maven:com.acme", "mylib", greetingsJava.path)),
          references.nodes.contains(Reference(Org, "billing", MainPath))
        )
      }
  }

  // ---- stand-ins ----

  /** The Maven repository: stand-in sources and binary jars. */
  private def publishing(sources: Path, binary: Path): ArtifactSource[IO] =
    new ArtifactSource[IO] {
      def artifactIds(groupId: String, prefix: String): IO[List[String]]                  = IO.pure(Nil)
      def fetch(coordinates: MavenCoordinates): IO[Either[FetchFailure, FetchedArtifact]] =
        IO.pure(
          Right(
            FetchedArtifact(
              ResolvedJar(coordinates, binary),
              Some(sources),
              Nil
            )
          )
        )
    }

  /** scip-java: the index of [[published]], written where the real one writes its own. */
  private val building: ArtifactIndexBuilder[IO] =
    new ArtifactIndexBuilder[IO] {
      def build(artifact: FetchedArtifact, work: Path): IO[Either[BuildFailure, BuiltIndex]] = {
        val root  = work / "src"
        val index = work / "index.scip"
        Files[IO].createDirectories(root) *>
          fs2.Stream
            .chunk(fs2.Chunk.byteVector(published.indexBytes))
            .through(Files[IO].writeAll(index))
            .compile
            .drain
            .as(Right(BuiltIndex(index, root)))
      }
    }

  /** The in-memory object store hands out `memory://` URLs nothing can PUT to. This takes
    * the indexer's PUT to one and stores it, and passes everything else on.
    */
  private def storing(http: Client[IO], objects: InMemoryObjectStore): Client[IO] =
    Client[IO] { request =>
      if request.uri.scheme.exists(_.value == "memory") then
        Resource.eval(
          request.body.compile
            .to(ByteVector)
            .flatMap(objects.put(request.uri.path.renderString.stripPrefix("/"), _))
            .as(Response[IO](Status.Ok))
        )
      else http.run(request)
    }

  private def resolve(env: Env): IO[Resolved] =
    CrossRepoIngest.graphql[Resolved](
      env,
      admin,
      s"""{ symbol(text: "$OldGreet") {
         |    resolution definition { repoOwner repoName path commitSha } } }""".stripMargin,
      "symbol"
    )

  private def serve(routes: HttpRoutes[Task]): Resource[IO, Server] = {
    given Network[Task] = Network.forAsync[Task]
    Resource
      .make(
        runZio(
          EmberServerBuilder
            .default[Task]
            .withHost(host"127.0.0.1")
            .withPort(port"0")
            .withHttpApp(routes.orNotFound)
            .build
            .allocated
        )
      )((_, release) => runZio(release))
      .map(_._1)
  }
}
