package horizon.api

import java.time.Instant
import java.util.UUID

import scala.concurrent.duration.FiniteDuration

import caliban.{CalibanError, GraphQLRequest}
import cats.effect.std.Dispatcher
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import fs2.Stream
import scodec.bits.ByteVector
import weaver.SimpleIOSuite
import zio.{Runtime, Unsafe, ZEnvironment}

import horizon.auth.{
  AuthenticatedSession,
  CipherKeys,
  DataKey,
  GheActionsOidc,
  GheActionsOidcConfig,
  GheOAuth,
  GheOAuthConfig,
  JwksSource,
  TokenCipher,
  UserId
}
import horizon.db.{Jdbc, Rows, Sessions, SnapshotKind, TestPostgres, Visibility}
import horizon.ingest.{RepoCoordinates, SnapshotIngest, SnapshotRequest}
import horizon.objects.{
  InMemoryObjectStore,
  ObjectKeys,
  ObjectStore,
  ObjectUri,
  PresignedUpload,
  StoredObject
}
import horizon.occurrence.{OccurrenceBlob, OccurrenceBlobContents, SourceText}
import horizon.scip.index.{Fixtures, ScipDocument, ScipOccurrence, ScipRange, SymbolInformation}

import Jdbc.*

/** End-to-end GraphQL navigation tests covering revision lookup, local symbols,
  * end-exclusive ranges, lazy/scoped `ReferenceConnection`, multi-version
  * `Symbol.definitions`, snapshot-scoped `Symbol.relationships`, and transitive
  * recursive-CTE `Symbol.implementations`.
  */
object NavigationApiSuite extends SimpleIOSuite {

  private val database = TestPostgres.migrated("api_navigation")

  private val human = ViewerContext(
    RequestIdentity.Human(
      AuthenticatedSession(UserId(1L), "octocat", "token", Nil, Instant.MAX)
    ),
    RepoAccess.signedIn(Set.empty)
  )

  private def runZio[A](task: zio.Task[A]): IO[A] =
    IO.fromFuture(IO(Unsafe.unsafe(implicit u => Runtime.default.unsafe.runToFuture(task))))

  private final class CountingObjectStore(
      delegate: InMemoryObjectStore,
      gets: Ref[IO, Int]
  ) extends ObjectStore[IO] {
    def getCount: IO[Int]                                                                = gets.get
    def resetGetCount: IO[Unit]                                                          = gets.set(0)
    override def uriOf(key: String): ObjectUri                                           = delegate.uriOf(key)
    override def put(key: String, bytes: ByteVector): IO[ObjectUri]                      = delegate.put(key, bytes)
    override def get(uri: ObjectUri): IO[ByteVector]                                     = gets.update(_ + 1) *> delegate.get(uri)
    override def read(uri: ObjectUri): Stream[IO, Byte]                                  = delegate.read(uri)
    override def stat(key: String): IO[Option[StoredObject]]                             = delegate.stat(key)
    override def presignPut(key: String, expiresIn: FiniteDuration): IO[PresignedUpload] =
      delegate.presignPut(key, expiresIn)
    override def deletePrefix(prefix: String): IO[Int] = delegate.deletePrefix(prefix)
    override def delete(keys: List[String]): IO[Int]   = delegate.delete(keys)
  }

  private val noClient: org.http4s.client.Client[IO] =
    org.http4s.client
      .Client[IO](_ => Resource.eval(IO.raiseError(new UnsupportedOperationException)))

  private val oauthConfig: GheOAuthConfig = GheOAuthConfig(
    host = org.http4s.Uri.unsafeFromString("https://ghe.example.com"),
    apiBase = org.http4s.Uri.unsafeFromString("https://ghe.example.com/api/v3"),
    clientId = "c",
    clientSecret = "s",
    redirectUri = org.http4s.Uri.unsafeFromString("https://horizon.example.com/callback"),
    scopes = List("read:user")
  )

  private def withEnv[A](objects: ObjectStore[IO])(use: Env => IO[A]): IO[A] =
    (Sessions.pooled(database.config), Dispatcher.parallel[IO]).tupled.use { (pool, dispatcher) =>
      val resources = AppResources(
        pool = pool,
        objects = objects,
        gheActionsOidc = GheActionsOidc.instance(
          new JwksSource[IO] {
            override def current: IO[com.nimbusds.jose.jwk.JWKSet] =
              IO.raiseError(new UnsupportedOperationException)
            override def forceRefresh: IO[com.nimbusds.jose.jwk.JWKSet] =
              IO.raiseError(new UnsupportedOperationException)
          },
          GheActionsOidcConfig(
            issuer = "https://ghe.example.com",
            audience = "horizon",
            jwksUri = org.http4s.Uri.unsafeFromString("https://ghe.example.com/jwks")
          )
        ),
        gheOAuth = GheOAuth.instance(noClient, oauthConfig),
        gheDeviceAuth = horizon.auth.GheDeviceAuth.instance(noClient, oauthConfig),
        sessionCipher =
          TokenCipher.instance(CipherKeys.fixed(ByteVector.fill(DataKey.Bytes.toLong)(7))),
        repoGrants = ApiHarness.NoGrants,
        gheRepositories = ApiHarness.NoGheRepositories,
        syncRepositories = horizon.auth.SyncRepositories.disabled,
        runner = ApiHarness.runner(dispatcher),
        requests = horizon.api.http.RequestTelemetry.noop
      )
      use(Env.live(resources))
    }

  private def execute(
      env: Env,
      query: String
  ): IO[caliban.GraphQLResponse[CalibanError]] =
    runZio {
      GraphQLApi.build(env).flatMap { api =>
        zio.ZIO.fromEither(api.interpreterEither).flatMap { interpreter =>
          interpreter
            .provideEnvironment(ZEnvironment(human))
            .executeRequest(GraphQLRequest(query = Some(query)))
        }
      }
    }

  private def setBlobUri(docId: Long, uri: String): Unit =
    database.withConnection { conn =>
      val _ = conn.exec("UPDATE document SET occurrence_blob_uri = ? WHERE id = ?", uri, docId)
    }

  private def setSourceUri(docId: Long, uri: String): Unit =
    database.withConnection { conn =>
      val _ = conn.exec("UPDATE document SET source_uri = ? WHERE id = ?", uri, docId)
    }

  test("Repository.snapshot(revision) resolves SHA, short branch, short tag, and full ref") {
    val branchSha = Rows.sha(1001)
    val tagSha    = Rows.sha(1002)
    database.withConnection { conn =>
      val rows = Rows(conn)
      val repo = rows.repo("nav-rev", "lib", "public")
      val _    =
        rows.snapshot(repo, commitSha = branchSha, kind = "branch_head", ref = "refs/heads/main")
      val _ = rows.snapshot(repo, commitSha = tagSha, kind = "release", ref = "refs/tags/v1.2.3")
    }

    for {
      store <- InMemoryObjectStore.create
      res   <- withEnv(store) { env =>
               val query =
                 s"""{
                    |  repository(owner: "nav-rev", name: "lib") {
                    |    byDefault: snapshot { commitSha }
                    |    byBranch: snapshot(revision: "main") { commitSha }
                    |    byFullBranch: snapshot(revision: "refs/heads/main") { commitSha }
                    |    byTag: snapshot(revision: "v1.2.3") { commitSha }
                    |    byFullTag: snapshot(revision: "refs/tags/v1.2.3") { commitSha }
                    |    bySha: snapshot(revision: "$tagSha") { commitSha }
                    |  }
                    |}""".stripMargin
               execute(env, query)
             }
    } yield {
      val s = res.toResponseValue.toString
      expect(res.errors.isEmpty) and
        expect(s.contains(s""""byDefault":{"commitSha":"$branchSha"}""")) and
        expect(s.contains(s""""byBranch":{"commitSha":"$branchSha"}""")) and
        expect(s.contains(s""""byFullBranch":{"commitSha":"$branchSha"}""")) and
        expect(s.contains(s""""byTag":{"commitSha":"$tagSha"}""")) and
        expect(s.contains(s""""byFullTag":{"commitSha":"$tagSha"}""")) and
        expect(s.contains(s""""bySha":{"commitSha":"$tagSha"}"""))
    }
  }

  test(
    "Document resolves local definitions, local references, hover, text, and end-exclusive boundaries"
  ) {
    val sha                     = Rows.sha(1101)
    val globalA                 = "scip-java maven maven/com.nav/localtest 1.0.0 com/nav/Alpha#"
    val (repoId, snapId, docId) = database.withConnection { conn =>
      val rows  = Rows(conn)
      val repo  = rows.repo("nav-doc", "localtest", "public")
      val snap  = rows.snapshot(repo, commitSha = sha, ref = "refs/heads/main")
      val doc   = rows.document(snap, "src/LocalTest.java")
      val symId = rows.symbol(globalA, repo)
      rows.definition(symId, snap, doc)
      (repo, snap, doc)
    }

    val scipDoc = ScipDocument(
      relativePath = "src/LocalTest.java",
      language = Some("java"),
      occurrences = Vector(
        // Local variable defined at (1, 4)-(1, 9), adjacent to globalA at (1, 9)-(1, 14)
        ScipOccurrence(ScipRange(1, 4, 1, 9), "local 0", symbolRoles = 1, enclosingRange = None),
        ScipOccurrence(ScipRange(1, 9, 1, 14), globalA, symbolRoles = 1, enclosingRange = None),
        // Two references to local 0
        ScipOccurrence(ScipRange(2, 10, 2, 15), "local 0", symbolRoles = 0, enclosingRange = None),
        ScipOccurrence(ScipRange(3, 10, 3, 15), "local 0", symbolRoles = 0, enclosingRange = None)
      ),
      symbols = Vector(
        SymbolInformation(
          symbol = "local 0",
          kindNum = 0,
          displayName = Some("count"),
          documentation = Vector.empty,
          signature = Some("int count"),
          enclosingSymbol = Some(globalA),
          relationships = Vector.empty
        )
      ),
      text = None
    )

    for {
      rawStore <- InMemoryObjectStore.create
      uri      <- rawStore.put(
               ObjectKeys.occurrenceBlob(snapId, "src/LocalTest.java"),
               OccurrenceBlob.encode(OccurrenceBlobContents.of(scipDoc))
             )
      _       = setBlobUri(docId, uri.render)
      source <-
        rawStore.put(
          ObjectKeys.sourceText(
            repoId,
            SourceText.factsOf("class LocalTest {}\n").gitBlobSha,
            UUID.randomUUID()
          ),
          SourceText.encode("class LocalTest {}\n")
        )
      _    = setSourceUri(docId, source.render)
      res <- withEnv(rawStore) { env =>
               val query =
                 """{
                   |  repository(owner: "nav-doc", name: "localtest") {
                   |    snapshot {
                   |      document(path: "src/LocalTest.java") {
                   |        text
                   |        hover(line: 2, character: 10) { displayName signature }
                   |        localDef: definition(line: 2, character: 10) {
                   |          path commitSha ref range { startLine startCharacter endCharacter }
                   |        }
                   |        boundaryDef: definition(line: 1, character: 9) {
                   |          path range { startLine startCharacter endCharacter }
                   |        }
                   |        localRefs: references(line: 1, character: 4) {
                   |          totalCount
                   |          groups { path count }
                   |          nodes { path range { startLine startCharacter } }
                   |        }
                   |      }
                   |    }
                   |  }
                   |}""".stripMargin
               execute(env, query)
             }
    } yield {
      val s = res.toResponseValue.toString
      expect(res.errors.isEmpty) and
        expect(s.contains("class LocalTest {}")) and
        expect(s.contains(""""displayName":"count"""")) and
        expect(s.contains(""""signature":"int count"""")) and
        // Local definition lands at (1, 4)-(1, 9) with commitSha & ref
        expect(
          s.contains(
            s""""localDef":[{"path":"src/LocalTest.java","commitSha":"$sha","ref":"refs/heads/main","range":{"startLine":1,"startCharacter":4,"endCharacter":9}}]"""
          )
        ) and
        // Cursor at character 9 hits globalA (1, 9)-(1, 14), NOT local 0 (1, 4)-(1, 9), proving end-exclusive ranges
        expect(
          s.contains(
            """"boundaryDef":[{"path":"src/LocalTest.java","range":{"startLine":2,"startCharacter":13,"endCharacter":20}}]"""
          )
        ) and
        // Local references exclude the definition (2 refs, not 3)
        expect(s.contains(""""totalCount":2""")) and
        expect(s.contains(""""groups":[{"path":"src/LocalTest.java","count":2}]""")) and
        expect(s.contains(""""startLine":2""")) and
        expect(s.contains(""""startLine":3"""))
    }
  }

  test(
    "ReferenceConnection.nodes is lazy, excludes non-ready snapshots, and honors ReferenceScope"
  ) {
    val targetSym = "scip-java maven maven/com.scope/api 1.0.0 com/scope/Api#call()."

    val (snap1, doc1, snap2, doc2, snap3, doc3, doc4) = database.withConnection { conn =>
      val rows  = Rows(conn)
      val repo1 = rows.repo("scope-org-a", "svc-1", "public")
      val repo2 = rows.repo("scope-org-a", "svc-2", "public")
      val repo3 = rows.repo("scope-org-b", "svc-3", "public")

      val s1 =
        rows.snapshot(repo1, commitSha = Rows.sha(1201), status = "ready", ref = "refs/heads/main")
      val s1Sup = rows.snapshot(
        repo1,
        commitSha = Rows.sha(1202),
        status = "superseded",
        ref = "refs/heads/main"
      )
      val s1Ing = rows.snapshot(
        repo1,
        commitSha = Rows.sha(1203),
        status = "ingesting",
        ref = "refs/heads/main"
      )
      val s2 =
        rows.snapshot(repo2, commitSha = Rows.sha(1204), status = "ready", ref = "refs/heads/main")
      val s3 =
        rows.snapshot(repo3, commitSha = Rows.sha(1205), status = "ready", ref = "refs/heads/main")

      val d1   = rows.document(s1, "A.java")
      val d2   = rows.document(s1, "B.java")
      val dSup = rows.document(s1Sup, "Old.java")
      val dIng = rows.document(s1Ing, "Partial.java")
      val d3   = rows.document(s2, "C.java")
      val d4   = rows.document(s3, "D.java")

      val symId = rows.symbol(targetSym, repo1)
      rows.definition(symId, s1, d1)
      rows.posting(symId, d1, s1, repo1, refCount = 1, hasDefinition = true)
      rows.posting(symId, d2, s1, repo1, refCount = 2)
      rows.posting(symId, dSup, s1Sup, repo1, refCount = 10)
      rows.posting(symId, dIng, s1Ing, repo1, refCount = 20)
      rows.posting(symId, d3, s2, repo2, refCount = 3)
      rows.posting(symId, d4, s3, repo3, refCount = 4)
      (s1, d1, s2, d2, s3, d3, d4)
    }

    def blobFor(path: String, withDef: Boolean, refs: Int): OccurrenceBlobContents = {
      val defOcc =
        if withDef then Vector(ScipOccurrence(ScipRange(0, 0, 0, 4), targetSym, 1, None))
        else Vector.empty
      val refOccs =
        (1 to refs).toVector.map(i => ScipOccurrence(ScipRange(i, 0, i, 4), targetSym, 0, None))
      OccurrenceBlobContents.of(
        ScipDocument(path, Some("java"), defOcc ++ refOccs, Vector.empty, None)
      )
    }

    for {
      rawStore <- InMemoryObjectStore.create
      gets     <- Ref.of[IO, Int](0)
      store     = new CountingObjectStore(rawStore, gets)
      u1       <- store.put(
              ObjectKeys.occurrenceBlob(snap1, "A.java"),
              OccurrenceBlob.encode(blobFor("A.java", withDef = true, refs = 1))
            )
      u2 <- store.put(
              ObjectKeys.occurrenceBlob(snap1, "B.java"),
              OccurrenceBlob.encode(blobFor("B.java", withDef = false, refs = 2))
            )
      u3 <- store.put(
              ObjectKeys.occurrenceBlob(snap2, "C.java"),
              OccurrenceBlob.encode(blobFor("C.java", withDef = false, refs = 3))
            )
      u4 <- store.put(
              ObjectKeys.occurrenceBlob(snap3, "D.java"),
              OccurrenceBlob.encode(blobFor("D.java", withDef = false, refs = 4))
            )
      _       = setBlobUri(doc1, u1.render)
      _       = setBlobUri(doc2, u2.render)
      _       = setBlobUri(doc3, u3.render)
      _       = setBlobUri(doc4, u4.render)
      result <- withEnv(store) { env =>
                  for {
                    _          <- store.resetGetCount
                    groupsOnly <-
                      execute(
                        env,
                        s"""{ symbol(text: "$targetSym") { references(first: 10) { totalCount groups { path count } } } }"""
                      )
                    getsAfterGroups <- store.getCount
                    withNodes       <-
                      execute(
                        env,
                        s"""{ symbol(text: "$targetSym") { references(first: 10) { totalCount nodes { path } } } }"""
                      )
                    getsAfterNodes <- store.getCount
                    scoped         <- execute(
                                env,
                                """{
                                  |  repository(owner: "scope-org-a", name: "svc-1") {
                                  |    snapshot {
                                  |      document(path: "A.java") {
                                  |        docScope: references(line: 0, character: 0, scope: DOCUMENT) { totalCount }
                                  |        repoScope: references(line: 0, character: 0, scope: REPOSITORY) { totalCount }
                                  |        orgScope: references(line: 0, character: 0, scope: ORGANIZATION) { totalCount }
                                  |        globalScope: references(line: 0, character: 0, scope: GLOBAL) { totalCount }
                                  |      }
                                  |    }
                                  |  }
                                  |}""".stripMargin
                              )
                  } yield (groupsOnly, getsAfterGroups, withNodes, getsAfterNodes, scoped)
                }
    } yield {
      val (groupsOnly, getsAfterGroups, withNodes, getsAfterNodes, scoped) = result
      val groupsStr                                                        = groupsOnly.toResponseValue.toString
      val nodesStr                                                         = withNodes.toResponseValue.toString
      val scopedStr                                                        = scoped.toResponseValue.toString
      expect(groupsOnly.errors.isEmpty) and
        // Tier-1 query must NEVER fetch tier-2 blobs from object storage
        expect.same(0, getsAfterGroups) and
        // Ready postings only: 1 + 2 + 3 + 4 = 10 (NOT +10 superseded, NOT +20 ingesting)
        expect(groupsStr.contains(""""totalCount":10""")) and
        expect(!groupsStr.contains("Old.java")) and
        expect(!groupsStr.contains("Partial.java")) and
        // Selecting `nodes` fetches blobs and yields 10 reference nodes (excludes definition in A.java)
        expect(withNodes.errors.isEmpty) and
        expect.same(4, getsAfterNodes) and
        expect(nodesStr.contains(""""totalCount":10""")) and
        // Scopes: DOCUMENT=1, REPOSITORY=1+2=3, ORGANIZATION=1+2+3=6, GLOBAL=1+2+3+4=10
        expect(scoped.errors.isEmpty) and
        expect(scopedStr.contains(""""docScope":{"totalCount":1}""")) and
        expect(scopedStr.contains(""""repoScope":{"totalCount":3}""")) and
        expect(scopedStr.contains(""""orgScope":{"totalCount":6}""")) and
        expect(scopedStr.contains(""""globalScope":{"totalCount":10}"""))
    }
  }

  test(
    "references across repositories count a repository's default-branch head only; REPOSITORY scope reads the snapshot asked in"
  ) {
    val targetSym = "scip-java maven maven/com.heads/api 1.0.0 com/heads/Api#call()."

    val (featureSnapshot, featureDoc) = database.withConnection { conn =>
      val rows     = Rows(conn)
      val service  = rows.repo("heads-org", "service", "public")
      val branches = rows.repo("heads-org", "branches-only", "public")

      val main    = rows.snapshot(service, commitSha = Rows.sha(1601), ref = "refs/heads/main")
      val feature = rows.snapshot(service, commitSha = Rows.sha(1602), ref = "refs/heads/feature")
      val pull    = rows.snapshot(service, commitSha = Rows.sha(1603), ref = "refs/pull/7/merge")
      val release =
        rows.snapshot(service, commitSha = Rows.sha(1604), kind = "release", ref = "refs/tags/v1")
      // A repository whose default branch was never indexed stands for nothing across
      // repositories.
      val stray = rows.snapshot(branches, commitSha = Rows.sha(1605), ref = "refs/heads/topic")

      val symId = rows.symbol(targetSym, service)
      // The same call sites on every ref, as a branch off `main` has them, plus one file
      // that only the feature branch has.
      rows.posting(symId, rows.document(main, "Caller.java"), main, service, refCount = 2)
      rows.posting(symId, rows.document(feature, "Caller.java"), feature, service, refCount = 2)
      val added = rows.document(feature, "Added.java")
      rows.posting(symId, added, feature, service, refCount = 5)
      rows.posting(symId, rows.document(pull, "Caller.java"), pull, service, refCount = 2)
      rows.posting(symId, rows.document(release, "Caller.java"), release, service, refCount = 2)
      rows.posting(symId, rows.document(stray, "Stray.java"), stray, branches, refCount = 7)
      (feature, added)
    }

    val addedBlob = OccurrenceBlobContents.of(
      ScipDocument(
        "Added.java",
        Some("java"),
        (1 to 5).toVector.map(i => ScipOccurrence(ScipRange(i, 0, i, 4), targetSym, 0, None)),
        Vector.empty,
        None
      )
    )

    for {
      store <- InMemoryObjectStore.create
      uri   <- store.put(
               ObjectKeys.occurrenceBlob(featureSnapshot, "Added.java"),
               OccurrenceBlob.encode(addedBlob)
             )
      _       = setBlobUri(featureDoc, uri.render)
      result <-
        withEnv(store) { env =>
          for {
            bySymbol <-
              execute(
                env,
                s"""{ symbol(text: "$targetSym") { references(first: 10) { totalCount groups { path count } } } }"""
              )
            fromFeature <- execute(
                             env,
                             """{
                                  |  repository(owner: "heads-org", name: "service") {
                                  |    snapshot(revision: "refs/heads/feature") {
                                  |      document(path: "Added.java") {
                                  |        docScope: references(line: 1, character: 0, scope: DOCUMENT) { totalCount }
                                  |        repoScope: references(line: 1, character: 0, scope: REPOSITORY) { totalCount groups { path count } }
                                  |        orgScope: references(line: 1, character: 0, scope: ORGANIZATION) { totalCount }
                                  |        globalScope: references(line: 1, character: 0, scope: GLOBAL) { totalCount }
                                  |      }
                                  |    }
                                  |  }
                                  |}""".stripMargin
                           )
          } yield (bySymbol, fromFeature)
        }
    } yield {
      val (bySymbol, fromFeature) = result
      val bySymbolStr             = bySymbol.toResponseValue.toString
      val fromFeatureStr          = fromFeature.toResponseValue.toString
      expect(bySymbol.errors.isEmpty) and
        // `main`'s two, once: not the feature branch's, the pull request's or the release's
        // copies of them, and nothing from the repository with no default-branch snapshot.
        expect(bySymbolStr.contains(""""totalCount":2""")) and
        expect(bySymbolStr.contains(""""path":"Caller.java","count":2""")) and
        expect(!bySymbolStr.contains("Added.java")) and
        expect(!bySymbolStr.contains("Stray.java")) and
        expect(fromFeature.errors.isEmpty) and
        expect(fromFeatureStr.contains(""""docScope":{"totalCount":5}""")) and
        // The feature branch as checked out: its own two files, and no other ref's.
        expect(fromFeatureStr.contains(""""repoScope":{"totalCount":7""")) and
        expect(fromFeatureStr.contains(""""path":"Added.java","count":5""")) and
        // Asked from a branch, the wider scopes still answer from default branches.
        expect(fromFeatureStr.contains(""""orgScope":{"totalCount":2}""")) and
        expect(fromFeatureStr.contains(""""globalScope":{"totalCount":2}"""))
    }
  }

  test(
    "Symbol.definitions returns all versions, relationships scope to snapshot, and implementations walk transitively"
  ) {
    val ifaceV1    = "scip-java maven maven/com.hier/api 1.0.0 com/hier/Service#"
    val ifaceV2    = "scip-java maven maven/com.hier/api 2.0.0 com/hier/Service#"
    val absV1      = "scip-java maven maven/com.hier/base 1.0.0 com/hier/AbstractService#"
    val absV2      = "scip-java maven maven/com.hier/base 1.1.0 com/hier/AbstractService#"
    val concrete   = "scip-java maven maven/com.hier/app 2.0.0 com/hier/ConcreteService#"
    val secret     = "scip-java maven maven/com.hier/secret 1.0.0 com/hier/SecretService#"
    val relTarget1 = "scip-java maven maven/com.hier/dep 1.0.0 com/hier/TargetOne#"
    val relTarget2 = "scip-java maven maven/com.hier/dep 1.0.0 com/hier/TargetTwo#"

    val (snapV1, docV1) = database.withConnection { conn =>
      val rows     = Rows(conn)
      val apiRepo  = rows.repo("hier-org", "api", "public")
      val baseRepo = rows.repo("hier-org", "base", "public")
      val appRepo  = rows.repo("hier-org", "app", "public")
      val privRepo = rows.repo("hier-org", "secret", "private")

      val sApi1 = rows.snapshot(
        apiRepo,
        commitSha = Rows.sha(1301),
        kind = "release",
        ref = "refs/tags/v1.0.0"
      )
      val sApi2 = rows.snapshot(
        apiRepo,
        commitSha = Rows.sha(1302),
        kind = "release",
        ref = "refs/tags/v2.0.0"
      )
      val sBase = rows.snapshot(baseRepo, commitSha = Rows.sha(1303), ref = "refs/heads/main")
      val sApp  = rows.snapshot(appRepo, commitSha = Rows.sha(1304), ref = "refs/heads/main")
      val sPriv = rows.snapshot(privRepo, commitSha = Rows.sha(1305), ref = "refs/heads/main")

      val dApi1 = rows.document(sApi1, "Service.java")
      val dApi2 = rows.document(sApi2, "Service.java")
      val dBase = rows.document(sBase, "AbstractService.java")
      val dApp  = rows.document(sApp, "ConcreteService.java")
      val dPriv = rows.document(sPriv, "SecretService.java")

      val idIface1 = rows.symbol(ifaceV1, apiRepo)
      val idIface2 = rows.symbol(ifaceV2, apiRepo)
      val idAbs1   = rows.symbol(absV1, baseRepo)
      val idAbs2   = rows.symbol(absV2, baseRepo)
      val idConc   = rows.symbol(concrete, appRepo)
      val idSecret = rows.symbol(secret, privRepo)
      val idT1     = rows.symbol(relTarget1, apiRepo)
      val idT2     = rows.symbol(relTarget2, apiRepo)

      rows.definition(idIface1, sApi1, dApi1)
      rows.definition(idIface2, sApi2, dApi2)
      rows.definition(idAbs1, sBase, dBase)
      rows.definition(idConc, sApp, dApp)
      rows.definition(idSecret, sPriv, dPriv)

      // Transitive hierarchy across versions: ConcreteService -> AbstractService@1.1.0, AbstractService@1.0.0 -> Service@1.0.0
      rows.relationship(sBase, idAbs1, idIface1, flags = 2)
      rows.relationship(sApp, idConc, idAbs2, flags = 2)
      rows.relationship(sPriv, idSecret, idIface1, flags = 2)

      // Snapshot-scoped relationships for ifaceV1: sApi1 has TargetOne, sApi2 has TargetTwo
      rows.relationship(sApi1, idIface1, idT1, flags = 1)
      rows.relationship(sApi2, idIface1, idT2, flags = 1)
      (sApi1, dApi1)
    }

    val scipDoc = ScipDocument(
      relativePath = "Service.java",
      language = Some("java"),
      occurrences = Vector(ScipOccurrence(ScipRange(0, 0, 0, 7), ifaceV1, 1, None)),
      symbols = Vector.empty,
      text = None
    )

    for {
      store <- InMemoryObjectStore.create
      uri   <- store.put(
               ObjectKeys.occurrenceBlob(snapV1, "Service.java"),
               OccurrenceBlob.encode(OccurrenceBlobContents.of(scipDoc))
             )
      _    = setBlobUri(docV1, uri.render)
      res <- withEnv(store) { env =>
               val query =
                 s"""{
                    |  top: symbol(text: "$ifaceV1") {
                    |    definitions { repoName ref }
                    |    implementations(first: 10) { nodes { repoName path } }
                    |  }
                    |  repository(owner: "hier-org", name: "api") {
                    |    snapshot(revision: "v1.0.0") {
                    |      document(path: "Service.java") {
                    |        occurrences {
                    |          symbol {
                    |            relationships { symbol { text } }
                    |          }
                    |        }
                    |      }
                    |    }
                    |  }
                    |  excluded: symbol(text: "$ifaceV1") {
                    |    implementations(first: 10, excludeRepository: { owner: "hier-org", name: "base" }) {
                    |      nodes { path }
                    |    }
                    |  }
                    |}""".stripMargin
               execute(env, query)
             }
    } yield {
      val s = res.toResponseValue.toString
      expect(res.errors.isEmpty) and
        // Symbol.definitions spans both v1.0.0 and v2.0.0
        expect(s.contains("refs/tags/v1.0.0")) and
        expect(s.contains("refs/tags/v2.0.0")) and
        // Transitive implementations include AbstractService (hop 1) AND ConcreteService (hop 2 across versions), never SecretService
        expect(s.contains("AbstractService.java")) and
        expect(s.contains("ConcreteService.java")) and
        expect(!s.contains("SecretService.java")) and
        // Relationships viewed from v1.0.0 snapshot only contain TargetOne, not TargetTwo from v2.0.0
        expect(s.contains("TargetOne#")) and
        expect(!s.contains("TargetTwo#")) and {
          // Excluding `base` drops the implementor it declares, but the walk still passes
          // through it: ConcreteService, two hops away via AbstractService, stays.
          val excluded = s.substring(s.indexOf("\"excluded\""))
          expect(!excluded.contains("AbstractService.java"), excluded) and
            expect(excluded.contains("ConcreteService.java"), excluded)
        }
    }
  }

  test("Symbol.implementations resolves implementors in leaf repositories (sentinel packages)") {
    val iface    = "scip-java maven maven/com.leaf/api 1.0.0 com/leaf/Plugin#"
    val leafImpl = "scip-java maven . . com/app/MyPlugin#"

    database.withConnection { conn =>
      val rows     = Rows(conn)
      val apiRepo  = rows.repo("leaf-org", "api", "public")
      val leafRepo = rows.repo("leaf-org", "app", "public")

      val sApi = rows.snapshot(
        apiRepo,
        commitSha = Rows.sha(1401),
        kind = "release",
        ref = "refs/tags/v1.0.0"
      )
      val sLeaf = rows.snapshot(leafRepo, commitSha = Rows.sha(1402), ref = "refs/heads/main")

      val dApi  = rows.document(sApi, "Plugin.java")
      val dLeaf = rows.document(sLeaf, "MyPlugin.java")

      val idIface = rows.symbol(iface, apiRepo)
      val idLeaf  = rows.symbol(leafImpl, leafRepo)

      rows.definition(idIface, sApi, dApi)
      rows.definition(idLeaf, sLeaf, dLeaf)
      rows.relationship(sLeaf, idLeaf, idIface, flags = 2)
    }

    for {
      store <- InMemoryObjectStore.create
      res   <- withEnv(store) { env =>
               execute(
                 env,
                 s"""{
                    |  symbol(text: "$iface") {
                    |    implementations(first: 10) { nodes { repoName path } }
                    |  }
                    |}""".stripMargin
               )
             }
    } yield {
      val s = res.toResponseValue.toString
      expect(res.errors.isEmpty) and
        expect(s.contains("MyPlugin.java"), s)
    }
  }

  test("Symbol.implementations reaches another repository's type through an external symbol") {
    // ADR 0045. scip-go records, in the module's own index, that the standard library's
    // `bytes.Buffer` implements the module's `Writer`: an edge the library's index cannot
    // carry. Once a snapshot defines `bytes.Buffer`, the module's interface lists it.
    val writer = "scip-go gomod example.com/writers v0.1.0 `example.com/writers`/Writer#"
    val buffer = "scip-go gomod github.com/golang/go/src go1.22 bytes/Buffer#"
    val go     = Fixtures.goWritersFilled

    database.withConnection { conn =>
      val rows    = Rows(conn)
      val golang  = rows.repo("golang", "go", "public")
      val release = rows.snapshot(
        golang,
        commitSha = Rows.sha(1901),
        kind = "release",
        ref = "refs/tags/go1.22"
      )
      rows.definition(
        rows.symbol(buffer, golang),
        release,
        rows.document(release, "src/bytes/buffer.go")
      )
    }

    val request = SnapshotRequest(
      repo = RepoCoordinates("writers-org", "writers", "main", Visibility.Public),
      commitSha = Rows.sha(1902),
      ref = "refs/heads/main",
      kind = SnapshotKind.BranchHead,
      metadata = go.metadata
    )
    for {
      store <- InMemoryObjectStore.create
      _     <- Sessions
             .pooled(database.config)
             .use(
               SnapshotIngest
                 .instance(_, store)
                 .run(request, Stream.emits(go.documents), IO.pure(go.externalSymbols))
             )
      res <- withEnv(store) { env =>
               execute(
                 env,
                 s"""{
                    |  symbol(text: "$writer") {
                    |    implementations(first: 10) { nodes { repoName path } }
                    |  }
                    |}""".stripMargin
               )
             }
    } yield {
      val s = res.toResponseValue.toString
      expect(res.errors.isEmpty, res.errors.toString) and
        expect(s.contains("src/bytes/buffer.go"), s) and
        expect(s.contains("writers.go"), s)
    }
  }

  test("Document.text and blob reads deduplicate through DataSources within one query") {
    val sym                     = "scip-java maven maven/com.dedup/lib 1.0.0 com/dedup/Dedup#"
    val (repoId, snapId, docId) = database.withConnection { conn =>
      val rows = Rows(conn)
      val repo = rows.repo("dedup-org", "lib", "public")
      val snap = rows.snapshot(repo, commitSha = Rows.sha(1501), ref = "refs/heads/main")
      val doc  = rows.document(snap, "Dedup.java")
      val id   = rows.symbol(sym, repo)
      rows.definition(id, snap, doc)
      (repo, snap, doc)
    }
    val scipDoc = ScipDocument(
      relativePath = "Dedup.java",
      language = Some("java"),
      occurrences = Vector(ScipOccurrence(ScipRange(0, 0, 0, 5), sym, 1, None)),
      symbols = Vector.empty,
      text = Some("class Dedup {}\n")
    )

    for {
      backing <- InMemoryObjectStore.create
      blobUri <- backing.put(
                   ObjectKeys.occurrenceBlob(snapId, "Dedup.java"),
                   OccurrenceBlob.encode(OccurrenceBlobContents.of(scipDoc))
                 )
      sourceUri <-
        backing.put(
          ObjectKeys.sourceText(
            repoId,
            SourceText.factsOf("class Dedup {}\n").gitBlobSha,
            UUID.randomUUID()
          ),
          SourceText.encode("class Dedup {}\n")
        )
      _       = setBlobUri(docId, blobUri.render)
      _       = setSourceUri(docId, sourceUri.render)
      gets   <- Ref.of[IO, Map[String, Int]](Map.empty)
      counted = new ObjectStore[IO] {
                  override def uriOf(key: String): ObjectUri                      = backing.uriOf(key)
                  override def put(key: String, bytes: ByteVector): IO[ObjectUri] =
                    backing.put(key, bytes)
                  override def get(uri: ObjectUri): IO[ByteVector] =
                    gets.update(m => m.updated(uri.render, m.getOrElse(uri.render, 0) + 1)) *>
                      backing.get(uri)
                  override def read(uri: ObjectUri): Stream[IO, Byte]      = backing.read(uri)
                  override def stat(key: String): IO[Option[StoredObject]] = backing.stat(key)
                  override def presignPut(
                      key: String,
                      expiresIn: FiniteDuration
                  ): IO[PresignedUpload]                             = backing.presignPut(key, expiresIn)
                  override def deletePrefix(prefix: String): IO[Int] = backing.deletePrefix(prefix)
                  override def delete(keys: List[String]): IO[Int]   = backing.delete(keys)
                }
      res <- withEnv(counted) { env =>
               val query =
                 """{
                   |  repository(owner: "dedup-org", name: "lib") {
                   |    snapshot(revision: "main") {
                   |      document(path: "Dedup.java") {
                   |        t1: text
                   |        t2: text
                   |        t3: text
                   |        t4: text
                   |        occurrences { isDefinition }
                   |        hover(line: 0, character: 1) { displayName }
                   |        definition(line: 0, character: 1) { path }
                   |      }
                   |    }
                   |  }
                   |}""".stripMargin
               execute(env, query)
             }
      counts <- gets.get
    } yield expect.all(
      res.errors.isEmpty,
      counts.get(sourceUri.render).contains(1),
      counts.get(blobUri.render).contains(1)
    )
  }

  test("Snapshot.tree collapses descendants in SQL so a large directory does not hide siblings") {
    database.withConnection { conn =>
      val rows = Rows(conn)
      val repo = rows.repo("tree-org", "monorepo", "public")
      val snap = rows.snapshot(repo, commitSha = Rows.sha(1701), ref = "refs/heads/main")
      val _    = conn.exec(
        """INSERT INTO document (snapshot_id, relative_path)
           SELECT ?, 'a-large/pkg/File' || i || '.scala' FROM generate_series(1, 2050) AS i""",
        snap
      )
      val _ = rows.document(snap, "100%_done/sub/Special.scala")
      val _ = rows.document(snap, "100X_done/Other.scala")
      val _ = rows.document(snap, "build.sbt")
      val _ = rows.document(snap, "z-sibling/App.scala")
    }

    for {
      store <- InMemoryObjectStore.create
      res   <- withEnv(store) { env =>
               execute(
                 env,
                 """{
                   |  repository(owner: "tree-org", name: "monorepo") {
                   |    snapshot {
                   |      root: tree { path isDirectory }
                   |      escaped: tree(path: "100%_done") { path isDirectory }
                   |      sibling: tree(path: "z-sibling") { path isDirectory }
                   |    }
                   |  }
                   |}""".stripMargin
               )
             }
    } yield {
      val s = res.toResponseValue.toString
      expect(res.errors.isEmpty) and
        expect(
          s.contains(
            """"root":[{"path":"100%_done","isDirectory":true},{"path":"100X_done","isDirectory":true},{"path":"a-large","isDirectory":true},{"path":"build.sbt","isDirectory":false},{"path":"z-sibling","isDirectory":true}]"""
          ),
          s
        ) and
        expect(
          s.contains(""""escaped":[{"path":"100%_done/sub","isDirectory":true}]"""),
          s
        ) and
        expect(
          s.contains(""""sibling":[{"path":"z-sibling/App.scala","isDirectory":false}]"""),
          s
        )
    }
  }

  test("Snapshot.trees lists several directories in one statement, in the order asked") {
    database.withConnection { conn =>
      val rows = Rows(conn)
      val repo = rows.repo("trees-org", "lib", "public")
      val snap = rows.snapshot(repo, commitSha = Rows.sha(1751), ref = "refs/heads/main")
      List(
        "src/main/a.scala",
        "src/main/sub/b.scala",
        "src/top.scala",
        "100%_done/c.scala",
        "x.txt"
      )
        .foreach(path => rows.document(snap, path))
    }
    val tooMany = (0 to TreesArgs.MaxPaths).map(n => s"\"d$n\"").mkString(",")

    for {
      store <- InMemoryObjectStore.create
      res   <- withEnv(store) { env =>
               execute(
                 env,
                 """{
                   |  repository(owner: "trees-org", name: "lib") {
                   |    snapshot {
                   |      trees(paths: ["src/main/", "", "src", "missing", "100%_done", "src"]) {
                   |        path entries { path isDirectory }
                   |      }
                   |    }
                   |  }
                   |}""".stripMargin
               )
             }
      capped <- withEnv(store) { env =>
                  execute(
                    env,
                    s"""{ repository(owner: "trees-org", name: "lib") {
                       |  snapshot { trees(paths: [$tooMany]) { path } } } }""".stripMargin
                  )
                }
    } yield {
      val s = res.toResponseValue.toString
      expect(res.errors.isEmpty, res.errors.toString) and
        expect(
          s.contains(
            "\"trees\":[" +
              """{"path":"src/main/","entries":[{"path":"src/main/a.scala","isDirectory":false},{"path":"src/main/sub","isDirectory":true}]},""" +
              """{"path":"","entries":[{"path":"100%_done","isDirectory":true},{"path":"src","isDirectory":true},{"path":"x.txt","isDirectory":false}]},""" +
              """{"path":"src","entries":[{"path":"src/main","isDirectory":true},{"path":"src/top.scala","isDirectory":false}]},""" +
              """{"path":"missing","entries":[]},""" +
              """{"path":"100%_done","entries":[{"path":"100%_done/c.scala","isDirectory":false}]}]"""
          ),
          s
        ) and
        expect(capped.errors.exists(_.toString.contains("at most")), capped.errors.toString)
    }
  }

  test("Snapshot.documents answers the indexed paths in the order asked, and caps how many") {
    val (repoId, docs) = database.withConnection { conn =>
      val rows = Rows(conn)
      val repo = rows.repo("docs-org", "lib", "public")
      val snap = rows.snapshot(repo, commitSha = Rows.sha(1801), ref = "refs/heads/main")
      (repo, List("A.java", "B.java").map(path => path -> rows.document(snap, path)))
    }
    val tooMany = (0 to DocumentsArgs.MaxPaths).map(n => s"\"F$n.java\"").mkString(",")

    for {
      store <- InMemoryObjectStore.create
      _     <- docs.traverse_ { (path, docId) =>
             val text = s"class ${path.take(1)} {}\n"
             store
               .put(
                 ObjectKeys
                   .sourceText(repoId, SourceText.factsOf(text).gitBlobSha, UUID.randomUUID()),
                 SourceText.encode(text)
               )
               .map(uri => setSourceUri(docId, uri.render))
           }
      res <- withEnv(store) { env =>
               execute(
                 env,
                 """{
                   |  repository(owner: "docs-org", name: "lib") {
                   |    snapshot {
                   |      documents(paths: ["B.java", "Missing.java", "A.java", "B.java"]) { path text }
                   |    }
                   |  }
                   |}""".stripMargin
               )
             }
      capped <- withEnv(store) { env =>
                  execute(
                    env,
                    s"""{ repository(owner: "docs-org", name: "lib") {
                       |  snapshot { documents(paths: [$tooMany]) { path } } } }""".stripMargin
                  )
                }
    } yield {
      val s = res.toResponseValue.toString
      expect(res.errors.isEmpty, res.errors.toString) and
        expect(
          s.contains(
            """"documents":[{"path":"B.java","text":"class B {}\n"},{"path":"A.java","text":"class A {}\n"}]"""
          ),
          s
        ) and
        expect(capped.errors.exists(_.toString.contains("at most")), capped.errors.toString)
    }
  }

  test("a symbol named by its string has the relationships of the snapshot it resolved to") {
    // ADR 0053. Two services build a module from one template, under the same coordinates,
    // each generating it from the schema version it pins. Their symbols are one string.
    val gen     = "scip-java maven maven/com.tmpl/generated_3 0.1.0 orders/OrdersApiGen#"
    val shape24 = "scip-smithy maven maven/com.tmpl/orders 2.4.0 orders/OrdersApi#"
    val shape19 = "scip-smithy maven maven/com.tmpl/orders 1.9.0 orders/OrdersApi#"
    val draft   = "scip-smithy maven maven/com.tmpl/orders 3.0.0 orders/OrdersApi#"
    // Defined nowhere: all there is to say of it is what the indexes that use it state.
    val outside = "scip-java maven maven/com.tmpl/outside 1.0.0 out/Outside#"

    database.withConnection { conn =>
      val rows = Rows(conn)
      val a    = rows.repo("tmpl-org", "service-a", "public")
      val b    = rows.repo("tmpl-org", "service-b", "public")
      val sA   = rows.snapshot(a, commitSha = Rows.sha(2101))
      // A pull request of service-a's, which moves it to a schema nobody has released.
      val sPr = rows.snapshot(a, commitSha = Rows.sha(2102), ref = "refs/pull/7/merge")
      // Indexed last: the default branch's head the exact step takes.
      val sB = rows.snapshot(b, commitSha = Rows.sha(2103))

      val idGen = rows.symbol(gen, a)
      val id24  = rows.symbol(shape24, a)
      val id19  = rows.symbol(shape19, a)
      val idDr  = rows.symbol(draft, a)
      val idOut = rows.symbol(outside, a)
      val dA    = rows.document(sA, "a/OrdersApiGen.scala")
      val dPr   = rows.document(sPr, "a/OrdersApiGen.scala")
      val dB    = rows.document(sB, "b/OrdersApiGen.scala")

      rows.definition(idGen, sA, dA)
      rows.definition(idGen, sPr, dPr)
      rows.definition(idGen, sB, dB)
      rows.relationship(sA, idGen, id24, flags = 2)
      rows.relationship(sPr, idGen, idDr, flags = 2)
      rows.relationship(sB, idGen, id19, flags = 2)

      rows.posting(idOut, dA, sA, a)
      rows.posting(idOut, dB, sB, b)
      rows.relationship(sA, idOut, id24, flags = 2)
      rows.relationship(sB, idOut, id19, flags = 2)
    }

    val fields = "definition { repoName path } relationships { symbol { text } }"
    for {
      store <- InMemoryObjectStore.create
      res   <- withEnv(store) { env =>
               execute(
                 env,
                 s"""{
                    |  bare: symbol(text: "$gen") { $fields }
                    |  inA: symbol(text: "$gen", in: { owner: "tmpl-org", name: "service-a" }) { $fields }
                    |  inPr: symbol(
                    |    text: "$gen"
                    |    in: { owner: "tmpl-org", name: "service-a", revision: "refs/pull/7/merge" }
                    |  ) { $fields }
                    |  undefined: symbol(text: "$outside") { $fields }
                    |}""".stripMargin
               )
             }
    } yield {
      val s                                                            = res.toResponseValue.toString
      def answer(repo: String, path: String, targets: String*): String =
        s""""definition":{"repoName":"$repo","path":"$path"},"relationships":[""" +
          targets.map(text => s"""{"symbol":{"text":"$text"}}""").mkString(",") + "]"
      expect(res.errors.isEmpty, res.errors.toString) and
        // One provider's definition with that provider's supertype, not the three snapshots'.
        expect(
          s.contains(s""""bare":{${answer("service-b", "b/OrdersApiGen.scala", shape19)}}"""),
          s
        ) and
        expect(
          s.contains(s""""inA":{${answer("service-a", "a/OrdersApiGen.scala", shape24)}}"""),
          s
        ) and
        expect(
          s.contains(s""""inPr":{${answer("service-a", "a/OrdersApiGen.scala", draft)}}"""),
          s
        ) and
        expect(
          s.contains(s""""undefined":{"definition":null,"relationships":[""") &&
            s.contains(shape24) && s.contains(shape19),
          s
        )
    }
  }

  test("symbol(text, in) names a repository's own symbol, in a repository the viewer can read") {
    // ADR 0053: the sentinel package's symbols are one string in every repository that
    // publishes nothing, and each repository's is another symbol.
    val util    = "scip-java maven . . com/app/Util#"
    val handler = "scip-java maven . . com/app/Handler#"

    database.withConnection { conn =>
      val rows   = Rows(conn)
      val one    = rows.repo("leaf-in-org", "one", "public")
      val two    = rows.repo("leaf-in-org", "two", "public")
      val hidden = rows.repo("leaf-in-org", "hidden", "private")
      val sOne   = rows.snapshot(one, commitSha = Rows.sha(2201))
      val sTag   = rows.snapshot(
        one,
        commitSha = Rows.sha(2202),
        kind = "release",
        ref = "refs/tags/v1"
      )
      val sTwo    = rows.snapshot(two, commitSha = Rows.sha(2203))
      val sHidden = rows.snapshot(hidden, commitSha = Rows.sha(2204))

      val uOne = rows.symbol(util, one)
      val uTwo = rows.symbol(util, two)
      rows.definition(uOne, sOne, rows.document(sOne, "one/Util.java"))
      rows.definition(uOne, sTag, rows.document(sTag, "tagged/Util.java"))
      rows.definition(uTwo, sTwo, rows.document(sTwo, "two/Util.java"))
      rows.definition(
        rows.symbol(util, hidden),
        sHidden,
        rows.document(sHidden, "hidden/Util.java")
      )
      // Each repository's `Handler` extends its own `Util`.
      val hOne = rows.symbol(handler, one)
      val hTwo = rows.symbol(handler, two)
      rows.definition(hOne, sOne, rows.document(sOne, "one/Handler.java"))
      rows.definition(hTwo, sTwo, rows.document(sTwo, "two/Handler.java"))
      rows.relationship(sOne, hOne, uOne, flags = 2)
      rows.relationship(sTwo, hTwo, uTwo, flags = 2)
    }

    def in(name: String, revision: String = ""): String = {
      val at = if revision.isEmpty then "" else s""", revision: "$revision""""
      s"""in: { owner: "leaf-in-org", name: "$name"$at }"""
    }
    val fields =
      "definition { path } definitions { path } implementations(first: 10) { nodes { path } }"
    for {
      store <- InMemoryObjectStore.create
      res   <- withEnv(store) { env =>
               execute(
                 env,
                 s"""{
                    |  bare: symbol(text: "$util") { text }
                    |  one: symbol(text: "$util", ${in("one")}) { $fields }
                    |  two: symbol(text: "$util", ${in("two")}) { $fields }
                    |  tagged: symbol(text: "$util", ${in("one", "v1")}) { definition { path } }
                    |  hidden: symbol(text: "$util", ${in("hidden")}) { text }
                    |  nowhere: symbol(text: "$util", ${in("no-such-repository")}) { text }
                    |  unindexed: symbol(text: "$util", ${in("one", "no-such-branch")}) { text }
                    |  local: symbol(text: "local 3", ${in("one")}) { text }
                    |}""".stripMargin
               )
             }
    } yield {
      val s = res.toResponseValue.toString
      expect(res.errors.isEmpty, res.errors.toString) and
        expect(s.contains(""""bare":null"""), s) and
        expect(
          s.contains(
            """"one":{"definition":{"path":"one/Util.java"},"definitions":[{"path":"one/Util.java"},{"path":"tagged/Util.java"}],"implementations":{"nodes":[{"path":"one/Handler.java"}]}}"""
          ),
          s
        ) and
        expect(
          s.contains(
            """"two":{"definition":{"path":"two/Util.java"},"definitions":[{"path":"two/Util.java"}],"implementations":{"nodes":[{"path":"two/Handler.java"}]}}"""
          ),
          s
        ) and
        expect(s.contains(""""tagged":{"definition":{"path":"tagged/Util.java"}}"""), s) and
        expect(s.contains(""""hidden":null"""), s) and
        expect(s.contains(""""nowhere":null"""), s) and
        expect(s.contains(""""unindexed":null"""), s) and
        expect(s.contains(""""local":null"""), s)
    }
  }
}
