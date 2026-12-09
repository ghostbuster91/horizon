package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import scodec.bits.ByteVector
import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite

import horizon.db.*
import horizon.objects.{ObjectKeys, ObjectUri, RawUploadRetention}
import horizon.occurrence.SourceText
import horizon.scip.index.{ScipDocument, ScipOccurrence, ScipRange}

/** End-to-end tests for [[SnapshotGc]] against a real Postgres database and
  * [[horizon.objects.InMemoryObjectStore]].
  */
object SnapshotGcSuite extends SimpleIOSuite {

  private val sampleDocs = IngestHarness.realIndex.documents.take(2)

  test(
    "branch_head GC retains K on default_branch, latest ready on feature branches, and deletes S3 blobs"
  ) {
    val mainShas    = List("1" * 40, "2" * 40, "3" * 40, "4" * 40)
    val featureShas = List("5" * 40, "6" * 40)

    for {
      harness <- IngestHarness.create("gc_branch_heads")
      mainIds <-
        mainShas.traverse { sha =>
          harness
            .ingest(IngestHarness.request(commitSha = sha, ref = "refs/heads/main"), sampleDocs)
            .map(_.snapshotId)
        }
      featIds <-
        featureShas.traverse { sha =>
          harness
            .ingest(IngestHarness.request(commitSha = sha, ref = "refs/heads/feat"), sampleDocs)
            .map(_.snapshotId)
        }
      // Make ordering strictly deterministic independent of clock resolution.
      _ <- Sessions.single(harness.database.config).use { session =>
             (mainIds ++ featIds).zipWithIndex.traverse_ { (id, idx) =>
               session.execute(
                 sql"""UPDATE snapshot
                          SET indexed_at = now() - make_interval(secs => $float8)
                        WHERE id = ${Codecs.snapshotId}""".command
               )(((100 - idx) * 60).toDouble, id)
             }
           }
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc
                    .instance(sessions, harness.objects, GcPolicy(defaultBranchRetainCount = 2))
                    .runOnce
                }
      surviving <- harness.query(sql"SELECT id FROM snapshot ORDER BY id".query(Codecs.snapshotId))
      keys      <- harness.objects.keys
    } yield {
      val expectedKept = List(mainIds(2), mainIds(3), featIds(1)).sortBy(_.value)
      val droppedIds   = List(mainIds(0), mainIds(1), featIds(0))
      expect.all(
        report.branchHeadDropped == 3,
        // One object per document under the snapshot's prefix, its occurrence blob. Its
        // source text is the repository's (ADR 0033), and the kept snapshots still use it.
        report.blobsDeleted == 3 * sampleDocs.size,
        report.sourceTextsDeleted == 0,
        keys.count(_.startsWith(ObjectKeys.Repos)) == sampleDocs.size,
        surviving == expectedKept,
        droppedIds.forall(id => !keys.exists(_.startsWith(ObjectKeys.snapshotPrefix(id.value)))),
        expectedKept.forall(id => keys.exists(_.startsWith(ObjectKeys.snapshotPrefix(id.value))))
      )
    }
  }

  test(
    "an idle branch's or pull request's last snapshot is retired and dropped; the default branch, a protected ref, a release and a fresh branch are not"
  ) {
    def ingested(harness: IngestHarness, sha: String, ref: String): cats.effect.IO[SnapshotId] =
      harness
        .ingest(IngestHarness.request(commitSha = sha, ref = ref), sampleDocs)
        .map(_.snapshotId)

    for {
      harness      <- IngestHarness.create("gc_idle_refs")
      main         <- ingested(harness, "1" * 40, "refs/heads/main")
      idle         <- ingested(harness, "2" * 40, "refs/heads/idle")
      pull         <- ingested(harness, "3" * 40, "refs/pull/7/merge")
      fresh        <- ingested(harness, "4" * 40, "refs/heads/fresh")
      protectedRef <- harness
                        .ingest(
                          IngestHarness
                            .request(commitSha = "5" * 40, ref = "refs/heads/release-1.x")
                            .copy(fromProtectedRef = true),
                          sampleDocs
                        )
                        .map(_.snapshotId)
      release <- harness
                   .ingest(
                     IngestHarness.request(
                       kind = SnapshotKind.Release,
                       commitSha = "6" * 40,
                       ref = "refs/tags/v1"
                     ),
                     sampleDocs
                   )
                   .map(_.snapshotId)
      // Everything but `fresh` was last indexed long ago.
      _ <- Sessions.single(harness.database.config).use { session =>
             List(main, idle, pull, protectedRef, release).traverse_ { id =>
               session.execute(
                 sql"""UPDATE snapshot SET indexed_at = now() - interval '90 days'
                        WHERE id = ${Codecs.snapshotId}""".command
               )(id)
             }
           }
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc
                    .instance(
                      sessions,
                      harness.objects,
                      // The grace period keeps release GC, which is not under test, out of it.
                      GcPolicy(branchIdleRetention = 30.days, releaseGracePeriod = 365.days)
                    )
                    .runOnce
                }
      surviving <- harness.query(sql"SELECT id FROM snapshot ORDER BY id".query(Codecs.snapshotId))
      keys      <- harness.objects.keys
    } yield expect.all(
      report.idleRetired == 2,
      report.branchHeadDropped == 2,
      surviving == List(main, fresh, protectedRef, release).sortBy(_.value),
      List(idle, pull).forall(id =>
        !keys.exists(_.startsWith(ObjectKeys.snapshotPrefix(id.value)))
      ),
      keys.exists(_.startsWith(ObjectKeys.snapshotPrefix(fresh.value)))
    )
  }

  test(
    "failed snapshot GC drops old failed snapshots and their partial blobs, sparing recent ones"
  ) {
    for {
      harness <- IngestHarness.create("gc_failed")
      oldId   <- harness
                 .ingest(IngestHarness.request(commitSha = "1" * 40), sampleDocs)
                 .map(_.snapshotId)
      freshId <- harness
                   .ingest(IngestHarness.request(commitSha = "2" * 40), sampleDocs)
                   .map(_.snapshotId)
      _ <- Sessions.single(harness.database.config).use { session =>
             session.execute(
               sql"""UPDATE snapshot
                        SET status = 'failed', created_at = now() - interval '48 hours'
                      WHERE id = ${Codecs.snapshotId}""".command
             )(oldId) *>
               session.execute(
                 sql"""UPDATE snapshot
                          SET status = 'failed'
                        WHERE id = ${Codecs.snapshotId}""".command
               )(freshId)
           }
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc
                    .instance(sessions, harness.objects, GcPolicy(failedRetention = 24.hours))
                    .runOnce
                }
      surviving <- harness.query(sql"SELECT id FROM snapshot ORDER BY id".query(Codecs.snapshotId))
      keys      <- harness.objects.keys
    } yield expect.all(
      report.failedDropped == 1,
      report.blobsDeleted == sampleDocs.size,
      surviving == List(freshId),
      !keys.exists(_.startsWith(ObjectKeys.snapshotPrefix(oldId.value))),
      keys.exists(_.startsWith(ObjectKeys.snapshotPrefix(freshId.value)))
    )
  }

  test("release GC drops only unconsumed releases whose date has passed") {
    val symV1 = "scip-java maven maven/com.acme/lib 1.0.0 com/acme/Lib#"
    val symV2 = "scip-java maven maven/com.acme/lib 2.0.0 com/acme/Lib#"
    val symV3 = "scip-java maven maven/com.acme/lib 3.0.0 com/acme/Lib#"
    val range = ScipRange(0, 0, 0, 3)

    def definingDoc(symbol: String): Vector[ScipDocument] =
      Vector(
        ScipDocument(
          relativePath = "src/Lib.java",
          language = Some("java"),
          occurrences = Vector(ScipOccurrence(range, symbol, ScipOccurrence.DefinitionRole, None)),
          symbols = Vector.empty,
          // Each release's own text, so that v2's is no one else's once v2 is gone.
          text = Some(s"class Lib {} // $symbol\n")
        )
      )

    val consumerDoc = Vector(
      ScipDocument(
        relativePath = "src/App.java",
        language = Some("java"),
        occurrences = Vector(ScipOccurrence(range, symV1, 0, None)),
        symbols = Vector.empty,
        text = None
      )
    )

    for {
      harness <- IngestHarness.create("gc_releases")
      v1      <- harness
              .ingest(
                IngestHarness.request(
                  name = "lib",
                  kind = SnapshotKind.Release,
                  commitSha = "1" * 40,
                  ref = "refs/tags/v1.0.0"
                ),
                definingDoc(symV1)
              )
              .map(_.snapshotId)
      v2 <- harness
              .ingest(
                IngestHarness.request(
                  name = "lib",
                  kind = SnapshotKind.Release,
                  commitSha = "2" * 40,
                  ref = "refs/tags/v2.0.0"
                ),
                definingDoc(symV2)
              )
              .map(_.snapshotId)
      v3 <- harness
              .ingest(
                IngestHarness.request(
                  name = "lib",
                  kind = SnapshotKind.Release,
                  commitSha = "3" * 40,
                  ref = "refs/tags/v3.0.0"
                ),
                definingDoc(symV3)
              )
              .map(_.snapshotId)
      _ <- harness.ingest(
             IngestHarness.request(
               name = "app",
               kind = SnapshotKind.BranchHead,
               commitSha = "4" * 40,
               ref = "refs/heads/main"
             ),
             consumerDoc
           )
      // v1's and v2's dates have passed; v3 has none yet, being new to the collector.
      _ <- Sessions.single(harness.database.config).use { session =>
             List(v1, v2).traverse_ { id =>
               session.execute(
                 sql"""UPDATE snapshot
                          SET kept_until = now() - interval '2 hours'
                        WHERE id = ${Codecs.snapshotId}""".command
               )(id)
             }
           }
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc
                    .instance(sessions, harness.objects, GcPolicy(releaseGracePeriod = 14.days))
                    .runOnce
                }
      remainingReleases <- harness.query(
                             sql"SELECT id FROM snapshot WHERE kind = 'release' ORDER BY id"
                               .query(Codecs.snapshotId)
                           )
      // Both survivors are kept one period from this pass: v1 again, v3 for the first time.
      leased <- harness.one(
                  sql"""SELECT count(*) FROM snapshot
                         WHERE kind = 'release'
                           AND kept_until BETWEEN now() + interval '13 days'
                                              AND now() + interval '15 days'""".query(int8)
                )
      keys <- harness.objects.keys
    } yield expect.all(
      report.releaseDropped == 1,
      leased == 2L,
      // Since ADR 0038 a release keeps its occurrence blob, while its text is its
      // repository's (ADR 0033).
      report.blobsDeleted == 1,
      remainingReleases == List(v1, v3),
      // v2's text is used by nothing now, but was claimed within the grace period.
      report.sourceTextsDeleted == 0,
      keys.count(_.startsWith(ObjectKeys.Repos)) == 3
    )
  }

  test("a release nobody consumes yet is kept until its date, and asked about only then") {
    // ADR 0050 decision 7: a version is published before it is used.
    val docs = Vector(
      ScipDocument(
        relativePath = "src/Lib.java",
        language = Some("java"),
        occurrences = Vector(
          ScipOccurrence(
            ScipRange(0, 0, 0, 3),
            "scip-java maven maven/com.acme/fresh 1.0.0 com/acme/Lib#",
            ScipOccurrence.DefinitionRole,
            None
          )
        ),
        symbols = Vector.empty,
        text = None
      )
    )
    def pass(harness: IngestHarness): IO[GcReport] =
      Sessions.pooled(harness.database.config).use { sessions =>
        SnapshotGc
          .instance(sessions, harness.objects, GcPolicy(releaseGracePeriod = 14.days))
          .runOnce
      }
    for {
      harness <- IngestHarness.create("gc_release_lease")
      _       <-
        harness.ingest(
          IngestHarness.request(name = "fresh", kind = SnapshotKind.Release, ref = "refs/tags/v1"),
          docs
        )
      first  <- pass(harness)
      second <- pass(harness)
      _      <- harness.query(
             sql"UPDATE snapshot SET kept_until = now() - interval '1 minute' RETURNING id"
               .query(int8)
           )
      third     <- pass(harness)
      remaining <- harness.count("snapshot")
    } yield expect.all(
      first.releaseDropped == 0,
      second.releaseDropped == 0,
      third.releaseDropped == 1,
      remaining == 0L
    )
  }

  test("an idle head that carries a release stays, as that release") {
    for {
      harness <- IngestHarness.create("gc_idle_marked")
      head    <-
        harness
          .ingest(IngestHarness.request(commitSha = "1" * 40, ref = "refs/heads/1.x"), sampleDocs)
          .map(_.snapshotId)
      _ <- harness.query(
             sql"""UPDATE snapshot
                      SET release_ref = 'refs/tags/v1.9', indexed_at = now() - interval '90 days'
                  RETURNING id""".query(int8)
           )
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc
                    .instance(sessions, harness.objects, GcPolicy(branchIdleRetention = 30.days))
                    .runOnce
                }
      rows <- harness.query(
                sql"SELECT id, ref, kind, release_ref, status, kept_until IS NOT NULL FROM snapshot"
                  .query(Codecs.snapshotId *: text *: text *: text.opt *: text *: bool)
              )
    } yield expect.all(
      report.idleRetired == 1,
      report.branchHeadDropped == 0,
      // A release from this pass on, with its first date from this pass too.
      rows == List((head, "refs/tags/v1.9", "release", None, "ready", true))
    )
  }

  test(
    "GC sweeps abandoned ingesting snapshots and their S3 objects, sparing those with a running job"
  ) {
    val abandonedSha = "a" * 40
    val activeSha    = "b" * 40
    val payload      = ByteVector.encodeUtf8("bytes").getOrElse(unexpected("utf8"))
    val activeReq    = IngestHarness.request(commitSha = activeSha)

    for {
      harness     <- IngestHarness.create("gc_abandoned_ingesting")
      abandonedId <- harness
                       .ingest(IngestHarness.request(commitSha = abandonedSha), sampleDocs)
                       .map(_.snapshotId)
      activeId <- harness
                    .ingest(activeReq, sampleDocs)
                    .map(_.snapshotId)
      _ <- Sessions.single(harness.database.config).use { session =>
             val uploads = IndexUploads.sql(session, harness.objects)
             for {
               upload <- uploads.create(
                           activeReq.repo,
                           activeSha,
                           activeReq.ref,
                           activeReq.kind,
                           payload.size,
                           15.minutes
                         )
               _ <- harness.objects.put(
                      ObjectKeys.rawUpload(RawUploadRetention.Expiring, upload.id.value),
                      payload
                    )
               _ <- uploads.finalize(upload.id)
               _ <- IngestJobs.sql(session).claim("worker-1")
               _ <- List(abandonedId, activeId).traverse_ { id =>
                      session.execute(
                        sql"""UPDATE snapshot
                                 SET status = 'ingesting', created_at = now() - interval '48 hours'
                               WHERE id = ${Codecs.snapshotId}""".command
                      )(id)
                    }
             } yield ()
           }
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc
                    .instance(sessions, harness.objects, GcPolicy(failedRetention = 24.hours))
                    .runOnce
                }
      surviving <- harness.query(sql"SELECT id FROM snapshot ORDER BY id".query(Codecs.snapshotId))
      keys      <- harness.objects.keys
    } yield expect.all(
      report.failedDropped == 1,
      report.blobsDeleted == sampleDocs.size,
      surviving == List(activeId),
      !keys.exists(_.startsWith(ObjectKeys.snapshotPrefix(abandonedId.value))),
      keys.exists(_.startsWith(ObjectKeys.snapshotPrefix(activeId.value)))
    )
  }

  test("a stored text no document names is deleted after its grace period, a shared one kept") {
    // ADR 0033: `shared` is in both snapshots, `dropped` and `recentDropped` only in the
    // one GC drops, and `fresh` only in the one it keeps. Leaving `recentDropped` inside
    // the grace period verifies an unreferenced text is kept until its grace elapses.
    def doc(path: String, text: String): ScipDocument =
      ScipDocument(path, None, Vector.empty, Vector.empty, Some(text))
    val shared        = doc("Shared.md", "in both\n")
    val dropped       = doc("Dropped.md", "only in the first\n")
    val recentDropped = doc("RecentDropped.md", "only in the first, claimed recently\n")
    val fresh         = doc("Fresh.md", "only in the second\n")
    for {
      harness <- IngestHarness.create("gc_source_texts")
      _       <-
        harness.ingest(
          IngestHarness.request(commitSha = "1" * 40),
          Vector(shared, dropped, recentDropped)
        )
      _      <- harness.ingest(IngestHarness.request(commitSha = "2" * 40), Vector(shared, fresh))
      before <- harness.objects.keys
      // Backdate every row except `recentDropped` past the grace period so `shared` and
      // `fresh` are kept only because documents still name them, `recentDropped` only
      // because its grace period has not elapsed, and `dropped` is deleted.
      _ <- Sessions
             .single(harness.database.config)
             .use(
               _.execute(
                 sql"""UPDATE source_text SET last_used_at = now() - interval '2 days'
                      WHERE git_blob_sha <> $text""".command
               )(SourceText.factsOf("only in the first, claimed recently\n").gitBlobSha)
             )
      unused <-
        harness.count(
          "source_text st WHERE NOT EXISTS (SELECT 1 FROM document d WHERE d.source_text_id = st.id)"
        )
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc
                    .instance(
                      sessions,
                      harness.objects,
                      GcPolicy(defaultBranchRetainCount = 1, sourceTextGracePeriod = 1.day)
                    )
                    .runOnce
                }
      after <- harness.objects.keys
      rows  <- harness.query(sql"SELECT uri FROM source_text ORDER BY id".query(text))
    } yield {
      def shaPrefixOf(document: ScipDocument): String =
        s"${ObjectKeys.Repos}1/sources/${SourceText.factsOf(document.text.getOrElse("")).gitBlobSha}/"
      val texts = after.filter(_.startsWith(ObjectKeys.Repos))
      expect.all(
        unused == 0L,
        report.branchHeadDropped == 1,
        report.sourceTextsDeleted == 1,
        before.count(_.startsWith(ObjectKeys.Repos)) == 4,
        texts.size == 3,
        texts.exists(_.startsWith(shaPrefixOf(shared))),
        texts.exists(_.startsWith(shaPrefixOf(recentDropped))),
        texts.exists(_.startsWith(shaPrefixOf(fresh))),
        !texts.exists(_.startsWith(shaPrefixOf(dropped))),
        rows.size == 3,
        rows.forall(uri => texts.exists(uri.endsWith))
      )
    }
  }

  test(
    "re-ingesting a text after GC deletes its row uses a new object key so GC's delayed object delete leaves it intact"
  ) {
    val doc = ScipDocument("Reuse.md", None, Vector.empty, Vector.empty, Some("reused content\n"))
    for {
      harness <- IngestHarness.create("gc_source_text_aba")
      _       <- harness.ingest(IngestHarness.request(commitSha = "1" * 40), Vector(doc))
      oldUri  <- harness.one(sql"SELECT uri FROM source_text".query(text))
      oldKey   = ObjectUri.parse(oldUri).fold(err => unexpected(err.message), _.key)
      // Simulate GC having dropped the snapshot and committed DELETE FROM source_text,
      // before its `objects.delete(List(oldKey))` call executes.
      _ <- Sessions.single(harness.database.config).use { session =>
             session.execute(sql"DELETE FROM snapshot".command) *>
               session.execute(sql"DELETE FROM source_text".command)
           }
      // Concurrent ingest re-claims and re-uploads the exact same content.
      _      <- harness.ingest(IngestHarness.request(commitSha = "2" * 40), Vector(doc))
      newUri <- harness.one(sql"SELECT uri FROM source_text".query(text))
      newKey  = ObjectUri.parse(newUri).fold(err => unexpected(err.message), _.key)
      // Now GC's delayed S3 delete for the old row runs.
      _       <- harness.objects.delete(List(oldKey))
      oldStat <- harness.objects.stat(oldKey)
      bytes   <-
        harness.objects.get(ObjectUri.parse(newUri).fold(err => unexpected(err.message), identity))
    } yield expect.all(
      oldKey != newKey,
      oldStat.isEmpty,
      SourceText.decode(bytes) == Right("reused content\n")
    )
  }

  test("GC marks expired uploads abandoned and prunes expired oauth attempts and old sessions") {
    val payload = ByteVector.encodeUtf8("bytes").getOrElse(unexpected("utf8"))
    val repo    = RepoCoordinates(
      org = "acme",
      name = "housekeeping",
      defaultBranch = "main",
      visibility = Visibility.Internal
    )

    for {
      harness <- IngestHarness.create("gc_housekeeping")
      ids     <- Sessions.single(harness.database.config).use { session =>
               val uploads = IndexUploads.sql(session, harness.objects)
               for {
                 expired <- uploads.create(
                              repo,
                              "1" * 40,
                              "refs/heads/main",
                              SnapshotKind.BranchHead,
                              payload.size,
                              15.minutes
                            )
                 active <- uploads.create(
                             repo,
                             "2" * 40,
                             "refs/heads/main",
                             SnapshotKind.BranchHead,
                             payload.size,
                             15.minutes
                           )
                 finalized <- uploads.create(
                                repo,
                                "3" * 40,
                                "refs/heads/main",
                                SnapshotKind.BranchHead,
                                payload.size,
                                15.minutes
                              )
                 _ <- harness.objects.put(
                        ObjectKeys.rawUpload(RawUploadRetention.Expiring, finalized.id.value),
                        payload
                      )
                 _ <- uploads.finalize(finalized.id)
                 _ <- session.execute(
                        sql"""UPDATE index_upload
                                 SET expires_at = now() - interval '1 hour'
                               WHERE id = ${Codecs.uploadId}""".command
                      )(expired.id)
                 // Auth rows: 1 expired + 1 live oauth_attempt; 1 old expired + 1 recent expired + 1 live session.
                 _ <- session.execute(
                        sql"""INSERT INTO oauth_attempt (state, code_verifier, expires_at)
                              VALUES ('expired-state', 'v1', now() - interval '10 minutes'),
                                     ('live-state',    'v2', now() + interval '10 minutes')""".command
                      )
                 userId <- session.unique(
                             sql"""INSERT INTO app_user (ghe_user_id, ghe_login)
                                   VALUES (42, 'alice')
                                   RETURNING id""".query(int8)
                           )
                 _ <- session.execute(
                        sql"""WITH u AS (SELECT $int8::bigint AS id)
                              INSERT INTO session (token_hash, user_id, encrypted_access_token, scopes, expires_at)
                              SELECT decode('0101010101010101010101010101010101010101010101010101010101010101', 'hex'), u.id, decode('01', 'hex'), 'repo', now() - interval '10 days' FROM u
                              UNION ALL
                              SELECT decode('0202020202020202020202020202020202020202020202020202020202020202', 'hex'), u.id, decode('02', 'hex'), 'repo', now() - interval '1 day' FROM u
                              UNION ALL
                              SELECT decode('0303030303030303030303030303030303030303030303030303030303030303', 'hex'), u.id, decode('03', 'hex'), 'repo', now() + interval '1 day' FROM u""".command
                      )(userId)
               } yield (expired.id, active.id, finalized.id)
             }
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc
                    .instance(sessions, harness.objects, GcPolicy(sessionExpiredRetention = 7.days))
                    .runOnce
                }
      states <- Sessions.single(harness.database.config).use { session =>
                  List(ids._1, ids._2, ids._3).traverse(id =>
                    session.unique(
                      sql"SELECT state FROM index_upload WHERE id = ${Codecs.uploadId}".query(text)
                    )(id)
                  )
                }
      remainingOAuth    <- harness.count("oauth_attempt")
      remainingSessions <- harness.count("session")
    } yield expect.all(
      report.uploadsAbandoned == 1,
      report.oauthAttemptsDeleted == 1,
      report.sessionsDeleted == 1,
      states == List("abandoned", "awaiting_upload", "finalized"),
      remainingOAuth == 1L,
      remainingSessions == 2L
    )
  }

  test("GC drops a staged dependency list once its job is finished, and keeps a queued one's") {
    val repo = RepoCoordinates("acme", "deps", "main", Visibility.Internal)
    val list = Some(Vector(ResolvedDependency("maven/org.example/lib", "1.0")))
    for {
      harness <- IngestHarness.create("gc_dependency_lists")
      ids     <- Sessions.single(harness.database.config).use { session =>
               val uploads            = IndexUploads.sql(session, harness.objects)
               def created(sha: Char) =
                 uploads.create(
                   repo,
                   sha.toString * 40,
                   "refs/heads/main",
                   SnapshotKind.BranchHead,
                   10,
                   15.minutes,
                   dependencies = list
                 )
               for {
                 done   <- created('a')
                 queued <- created('b')
                 _      <- List(done, queued).traverse_(upload =>
                        harness.objects.put(
                          ObjectKeys.rawUpload(RawUploadRetention.Expiring, upload.id.value),
                          scodec.bits.ByteVector.fill(10)(1)
                        ) *> uploads.finalize(upload.id)
                      )
                 _ <-
                   session.execute(
                     sql"UPDATE ingest_job SET status = 'ready' WHERE upload_id = ${Codecs.uploadId}".command
                   )(done.id)
               } yield (done.id, queued.id)
             }
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc.instance(sessions, harness.objects).runOnce
                }
      left <- Sessions
                .single(harness.database.config)
                .use(
                  _.execute(
                    sql"SELECT upload_id FROM index_upload_dependency".query(Codecs.uploadId)
                  )
                )
    } yield expect.all(report.dependencyListsDropped == 1, left == List(ids._2))
  }

  test("GC clears staged untracked paths once the job is finished, and keeps a queued one's") {
    val repo = RepoCoordinates("acme", "generated", "main", Visibility.Internal)
    for {
      harness <- IngestHarness.create("gc_untracked_paths")
      ids     <- Sessions.single(harness.database.config).use { session =>
               val uploads            = IndexUploads.sql(session, harness.objects)
               def created(sha: Char) =
                 uploads.create(
                   repo,
                   sha.toString * 40,
                   "refs/heads/main",
                   SnapshotKind.BranchHead,
                   10,
                   15.minutes,
                   untrackedPaths = Some(Vector("target/Gen.java"))
                 )
               for {
                 done   <- created('a')
                 queued <- created('b')
                 _      <- List(done, queued).traverse_(upload =>
                        harness.objects.put(
                          ObjectKeys.rawUpload(RawUploadRetention.Expiring, upload.id.value),
                          scodec.bits.ByteVector.fill(10)(1)
                        ) *> uploads.finalize(upload.id)
                      )
                 _ <-
                   session.execute(
                     sql"UPDATE ingest_job SET status = 'ready' WHERE upload_id = ${Codecs.uploadId}".command
                   )(done.id)
               } yield (done.id, queued.id)
             }
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc.instance(sessions, harness.objects).runOnce
                }
      left <- Sessions.pooled(harness.database.config).use { sessions =>
                val uploads = IndexUploads.instance(sessions, harness.objects)
                (uploads.untrackedPaths(ids._1), uploads.untrackedPaths(ids._2)).tupled
              }
    } yield expect.all(
      report.untrackedListsDropped == 1,
      left == (None, Some(Vector("target/Gen.java")))
    )
  }

  test("GC prunes search rows for release-only source_texts while preserving the release's text") {
    val doc = ScipDocument(
      relativePath = "config/app.conf",
      language = None,
      text = Some("feature.flag = enabled\n"),
      occurrences = Vector.empty,
      symbols = Vector.empty
    )
    val replacement = doc.copy(text = Some("feature.flag = disabled\n"))

    for {
      harness <- IngestHarness.create("gc_release_only_search")
      // First on main (creates source_text + source_text_search), then tagged as a release.
      _ <- harness.ingest(
             IngestHarness.request(commitSha = "1" * 40, ref = "refs/heads/main"),
             Vector(doc)
           )
      _ <- harness.ingest(
             IngestHarness.request(
               kind = SnapshotKind.Release,
               commitSha = "2" * 40,
               ref = "refs/tags/v1.0.0"
             ),
             Vector(doc)
           )
      // Main moves on to a new version of the file; supersede & drop the old main snapshot.
      _ <- harness.ingest(
             IngestHarness.request(commitSha = "3" * 40, ref = "refs/heads/main"),
             Vector(replacement)
           )
      _ <-
        Sessions.single(harness.database.config).use { session =>
          session.execute(
            sql"UPDATE source_text SET last_used_at = now() - interval '48 hours'".command
          ) *>
            session.execute(
              sql"UPDATE snapshot SET indexed_at = now() - interval '48 hours' WHERE commit_sha = '1111111111111111111111111111111111111111'".command
            )
        }
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc
                    .instance(
                      sessions,
                      harness.objects,
                      GcPolicy(defaultBranchRetainCount = 1, sourceTextGracePeriod = 1.hour)
                    )
                    .runOnce
                }
      sourceCount <- harness.count("source_text")
      searchCount <- harness.count("source_text_search")
      keys        <- harness.objects.keys
    } yield expect.all(
      report.branchHeadDropped == 1,
      // Old source_text is still kept for the release, so not deleted from source_text or S3.
      report.sourceTextsDeleted == 0,
      sourceCount == 2L,
      keys.size == 2,
      // Only the live branch_head's search row remains; the release-only one was pruned.
      report.searchTextsPruned == 1,
      searchCount == 1L
    )
  }
}
