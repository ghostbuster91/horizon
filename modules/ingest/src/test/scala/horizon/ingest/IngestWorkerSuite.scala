package horizon.ingest

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.{Logger, LoggerContext}
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import org.typelevel.otel4s.trace.Tracer
import scodec.bits.ByteVector
import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite

import horizon.db.*
import horizon.objects.{ObjectKeys, ObjectStore, RawUploadRetention}
import horizon.scip.index.{Fixtures, ScipIndexReader, ToolInfo}
import horizon.telemetry.LogContext

/** End to end: a worker claiming a real job, over a real database, with the real
  * aggregated index as the upload's bytes — the same fixture [[SnapshotIngestSuite]]
  * ingests directly. What's under test here is everything SnapshotIngest's own suite
  * does not exercise: reading the raw index back out of object storage as a stream, and
  * reporting the result onto the job row.
  *
  * Every test gets its own database, as in [[IngestJobsSuite]].
  */
object IngestWorkerSuite extends SimpleIOSuite {

  private val repo = RepoCoordinates(
    org = "acme",
    name = "common",
    defaultBranch = "main",
    visibility = Visibility.Internal
  )

  private val commitSha            = "1" * 40
  private val rawIndex: ByteVector = ByteVector.view(Fixtures.bytes("java-common.index.scip"))

  test("runOnce claims the job, ingests the real index, and marks it ready") {
    for {
      harness        <- IngestHarness.create("worker_success")
      _              <- enqueue(harness, commitSha)
      claimed        <- run(harness)
      documents      <- harness.count("document")
      jobStatus      <- harness.one(sql"SELECT status FROM ingest_job".query(text))
      snapshotStatus <- harness.one(sql"SELECT status FROM snapshot".query(text))
    } yield expect.all(claimed, documents == 26L, jobStatus == "ready", snapshotStatus == "ready")
  }

  test(
    "a job for a commit a protected ref already indexed is ready on that snapshot, and says so"
  ) {
    val jobs =
      sql"""SELECT status, snapshot_id, documents_ingested, last_error
              FROM ingest_job ORDER BY id"""
        .query(text *: int8.opt *: int4 *: text.opt)
    for {
      harness <- IngestHarness.create("worker_kept")
      _       <- enqueue(harness, commitSha, fromProtectedRef = true)
      _       <- run(harness)
      // The same commit again, from an upload GHE does not vouch for (ADR 0026).
      _         <- enqueue(harness, commitSha)
      claimed   <- run(harness)
      snapshots <-
        harness.query(sql"SELECT id, from_protected_ref FROM snapshot".query(int8 *: bool))
      rows      <- harness.query(jobs)
      documents <- harness.count("document")
    } yield {
      val kept = snapshots.headOption.map(_._1)
      expect.all(
        claimed,
        snapshots.map(_._2) == List(true),
        rows == List(
          ("ready", kept, 26, None),
          ("ready", kept, 0, Some(IngestSummary.KeptNote))
        ),
        documents == 26L
      )
    }
  }

  test("the dependency list an upload sent is its snapshot's (ADR 0036)") {
    val listed = Vector(
      ResolvedDependency(
        "maven/org.apache.logging.log4j/log4j-core",
        "2.14.1",
        Some(DependencyScope.Compile)
      ),
      ResolvedDependency("maven/org.slf4j/slf4j-api", "2.0.9")
    )
    for {
      harness <- IngestHarness.create("worker_dependencies")
      _       <- enqueue(harness, commitSha, dependencies = Some(listed))
      _       <- enqueue(harness, "2" * 40)
      _       <- run(harness)
      _       <- run(harness)
      rows    <- harness.query(
                sql"""SELECT s.commit_sha, s.has_dependency_list, count(sd.package_id)::int,
                             count(sd.scope)::int
                        FROM snapshot s
                        LEFT JOIN snapshot_dependency sd ON sd.snapshot_id = s.id
                       GROUP BY s.commit_sha, s.has_dependency_list
                       ORDER BY s.commit_sha""".query(text *: bool *: int4 *: int4)
              )
      // The scope travels through staging: one of the two had one.
    } yield expect.same(List((commitSha, true, 2, 1), ("2" * 40, false, 0, 0)), rows)
  }

  test(
    "the untracked paths an upload sent mark its documents, and none sent is unknown (ADR 0046)"
  ) {
    for {
      harness   <- IngestHarness.create("worker_untracked")
      generated <- ScipIndexReader
                     .readAll(java.io.ByteArrayInputStream(rawIndex.toArray))
                     .map(_.documents.map(_.relativePath).min)
      // As the index names it, not as `document` does: ingest normalizes both alike.
      _    <- enqueue(harness, commitSha, untrackedPaths = Some(Vector(s"./$generated")))
      _    <- enqueue(harness, "2" * 40)
      _    <- run(harness)
      _    <- run(harness)
      rows <- harness.query(
                sql"""SELECT s.commit_sha, d.tracked, count(*)::int
                        FROM document d JOIN snapshot s ON s.id = d.snapshot_id
                       GROUP BY s.commit_sha, d.tracked
                       ORDER BY s.commit_sha, d.tracked""".query(text *: bool.opt *: int4)
              )
      untracked <- harness.query(
                     sql"SELECT relative_path FROM document WHERE tracked = false".query(text)
                   )
    } yield expect.same(
      List((commitSha, Some(false), 1), (commitSha, Some(true), 25), ("2" * 40, None, 26)),
      rows
    ) and expect.same(List(generated), untracked)
  }

  test("runOnce on an empty queue does nothing") {
    for {
      harness <- IngestHarness.create("worker_empty")
      claimed <- run(harness)
    } yield expect(!claimed)
  }

  test("a transient failure requeues the job with retry backoff") {
    for {
      harness <- IngestHarness.create("worker_failure")
      _       <- enqueue(harness, "2" * 40)
      claimed <- run(
                   harness,
                   Some(
                     ObservingObjectStore(
                       harness.objects,
                       onRead = _ => IO.raiseError(RuntimeException("object store unavailable"))
                     )
                   )
                 )
      status   <- harness.one(sql"SELECT status FROM ingest_job".query(text))
      error    <- harness.one(sql"SELECT last_error FROM ingest_job".query(text.opt))
      inFuture <- harness.one(sql"SELECT next_attempt_at > now() FROM ingest_job".query(bool))
    } yield expect.all(
      claimed,
      status == "queued",
      clue(error).exists(_.contains("object store unavailable")),
      inFuture
    )
  }

  test("permanent failures fail immediately on the first attempt without retrying") {
    for {
      harness <- IngestHarness.create("worker_permanent")
      // Bytes no retry will fix: the upload is not a SCIP index at all.
      _       <- enqueue(harness, "3" * 40, ByteVector.encodeAscii("not an index").toOption.get)
      claimed <- run(harness)
      row     <- harness.one(
               sql"SELECT status, attempts, last_error FROM ingest_job"
                 .query(text *: int4 *: text.opt)
             )
    } yield expect.all(
      claimed,
      row._1 == "failed",
      row._2 == 1,
      row._3.exists(_.contains("malformed SCIP index"))
    )
  }

  test("a snapshot's tools are the ones its upload named, whatever the index's metadata says") {
    // The CLI merges a job's indexes into one and says what made each (ADR 0049). The
    // list describes the snapshot; nothing compares it with the index any more.
    for {
      harness <- IngestHarness.create("worker_declared_tools")
      _       <- enqueue(
             harness,
             "7" * 40,
             ByteVector.view(Fixtures.bytes(Fixtures.GoUnicode)),
             tools = Vector(ToolInfo("scip-java", "0.12.3"), ToolInfo("scip-go", "0.1.26"))
           )
      claimed <- run(harness)
      status  <- harness.one(sql"SELECT status FROM ingest_job".query(text))
      tools   <- harness.query(
                 sql"SELECT name, version FROM snapshot_tool ORDER BY name".query(text *: text)
               )
    } yield expect.all(
      claimed,
      status == "ready",
      tools == List(("scip-go", "0.1.26"), ("scip-java", "0.12.3"))
    )
  }

  test("the aliases an upload staged become its snapshot's, and are then dropped from staging") {
    // ADR 0051: they travel with the upload, as the dependency list does.
    val stated = Vector(
      PackageAlias("maven/com.example/foo_3", "maven/com.example/foo_2.13"),
      PackageAlias(
        "maven/com.example/bundle",
        "maven/com.example/greeter",
        Some(("7.0.0", "1.1.0"))
      )
    )
    for {
      harness <- IngestHarness.create("worker_aliases")
      _       <- enqueue(harness, "7" * 40, aliases = stated)
      staged  <- harness.count("index_upload_alias")
      _       <- run(harness)
      aliases <- harness.query(
                   sql"SELECT name_a, name_b FROM snapshot_package_alias ORDER BY name_a"
                     .query(text *: text)
                 )
      copies <- harness.count("package_copy")
      report <- Sessions.pooled(harness.database.config).use { sessions =>
                  SnapshotGc.instance(sessions, harness.objects).runOnce
                }
      left <- harness.count("index_upload_alias")
    } yield expect.all(
      staged == 2L,
      aliases == List(
        ("maven/com.example/bundle", "maven/com.example/greeter"),
        ("maven/com.example/foo_2.13", "maven/com.example/foo_3")
      ),
      // `main` is the default branch of the upload's repository.
      copies == 1L,
      report.stagedAliasesDropped == 2,
      left == 0L
    )
  }

  test(
    "a branch's job waits for its commit's release to be ingested, without spending an attempt"
  ) {
    // ADR 0050: the tag's job is running. The branch's job neither deletes its snapshot
    // nor reports a commit nobody can read yet as indexed. It goes back to the queue, and
    // takes the head once the release is ready.
    val commit = "9" * 40
    val tag    = "refs/tags/v9.0.0"
    for {
      harness <- IngestHarness.create("worker_waits_for_release")
      _       <- enqueue(harness, commit, ref = tag, kind = SnapshotKind.Release)
      // Another worker has the release's job, and has placed its snapshot.
      held <- Sessions.single(harness.database.config).use { session =>
                for {
                  claimed <- IngestJobs.sql(session).claim("other-worker")
                  writer   = SnapshotWriter.sql(session, harness.objects)
                  repoId  <- writer.resolveRepo(repo)
                  placed  <- writer.replaceSnapshot(
                              repoId,
                              SnapshotRequest(
                                repo,
                                commit,
                                tag,
                                SnapshotKind.Release,
                                IngestHarness.metadata()
                              )
                            )
                } yield (claimed, placed.id)
              }
      (release, snapshot) = held
      _                  <- enqueue(harness, commit)
      claimed            <- run(harness)
      waiting            <- harness.one(
                   sql"""SELECT status, attempts, next_attempt_at > now(), last_error
                           FROM ingest_job ORDER BY id DESC LIMIT 1"""
                     .query(text *: int4 *: bool *: text.opt)
                 )
      during <- harness.one(sql"SELECT ref, kind, status FROM snapshot".query(text *: text *: text))
      // The release lands.
      _ <- Sessions.single(harness.database.config).use { session =>
             SnapshotWriter.sql(session, harness.objects).markReady(snapshot, 0.0) *>
               release.traverse_(IngestJobs.sql(session).markReady(_, snapshot, 0))
           }
      _ <-
        harness.query(sql"UPDATE ingest_job SET next_attempt_at = now() RETURNING id".query(int8))
      _      <- run(harness)
      landed <-
        harness.one(
          sql"""SELECT status, attempts, last_error FROM ingest_job ORDER BY id DESC LIMIT 1"""
            .query(text *: int4 *: text.opt)
        )
      after <- harness.one(
                 sql"SELECT ref, kind, release_ref, status FROM snapshot"
                   .query(text *: text *: text.opt *: text)
               )
    } yield expect.all(
      release.isDefined,
      claimed,
      waiting == (("queued", 0, true, None)),
      during == ((tag, "release", "ingesting")),
      landed == (("ready", 1, Some(IngestSummary.TookHeadNote))),
      after == (("refs/heads/main", "branch_head", Some(tag), "ready"))
    )
  }

  test("an upload that named no tool gets the one its index's metadata names") {
    for {
      harness <- IngestHarness.create("worker_metadata_tool")
      _       <- enqueue(harness, "7" * 40, ByteVector.view(Fixtures.bytes(Fixtures.GoUnicode)))
      _       <- run(harness)
      tools   <- harness.query(sql"SELECT name FROM snapshot_tool".query(text))
    } yield expect(tools == List("scip-go"))
  }

  test("the worker writes the relationships of the index's external symbols") {
    // They come after every document, so they are only complete once the stream has been
    // read: the worker hands ingest the reader's `externalSymbols`, not a value.
    for {
      harness <- IngestHarness.create("worker_external")
      _       <- enqueue(
             harness,
             "8" * 40,
             ByteVector.view(Fixtures.bytes(Fixtures.GoWriters))
           )
      claimed <- run(harness)
      status  <- harness.one(sql"SELECT status FROM ingest_job".query(text))
      edges   <- harness.count(
                 """symbol_relationship r JOIN symbol f ON f.id = r.from_symbol_id
                      WHERE f.symbol_text LIKE '%bytes/Buffer#'"""
               )
    } yield expect.all(claimed, status == "ready", edges == 1L)
  }

  test("a missing upload fails immediately, even though the read wraps the error") {
    // The index is read through fs2's toInputStream, which reports the store's NotFound
    // as `IOException("UpStream failed")`; retrying cannot bring the object back.
    for {
      harness <- IngestHarness.create("worker_missing_upload")
      _       <- enqueue(harness, "6" * 40)
      _       <- harness.objects.deletePrefix(ObjectKeys.RawUploads)
      claimed <- run(harness)
      row     <- harness.one(
               sql"SELECT status, attempts, last_error FROM ingest_job"
                 .query(text *: int4 *: text.opt)
             )
    } yield expect.all(
      claimed,
      row._1 == "failed",
      row._2 == 1,
      row._3.exists(_.startsWith("UpStream failed: "))
    )
  }

  test("runOnce updates documents_ingested progress while the job is running") {
    for {
      harness        <- IngestHarness.create("worker_progress")
      _              <- enqueue(harness, "4" * 40)
      seenCalls      <- Ref.of[IO, Int](0)
      observedMidRun <- Ref.of[IO, Option[(String, Int)]](None)
      // One source text is stored per document (ADR 0014), so the 15th is mid-run.
      observing = ObservingObjectStore(
                    harness.objects,
                    onPut = key =>
                      IO.whenA(key.contains("/sources/")) {
                        seenCalls.updateAndGet(_ + 1).flatMap { n =>
                          IO.whenA(n == 15) {
                            harness
                              .one(
                                sql"SELECT status, documents_ingested FROM ingest_job"
                                  .query(text *: int4)
                              )
                              .flatMap(row => observedMidRun.set(Some(row)))
                          }
                        }
                      }
                  )
      claimed <- run(harness, Some(observing))
      midRun  <- observedMidRun.get
      finalN  <- harness.one(sql"SELECT documents_ingested FROM ingest_job".query(int4))
    } yield expect.all(
      claimed,
      midRun.exists((status, count) => status == "running" && count >= 10),
      finalN == 26
    )
  }

  test("canceling runOnce releases the claimed job back to queued without burning an attempt") {
    for {
      harness <- IngestHarness.create("worker_cancel")
      _       <- enqueue(harness, "5" * 40)
      started <- Deferred[IO, Unit]
      // Blocks on the first object ingest writes: an ordinary, cancelable effect. (Blocking
      // the upload's read instead would park inside the index reader's `IO.blocking`
      // read, which cancellation cannot interrupt.)
      blocking = ObservingObjectStore(
                   harness.objects,
                   onPut = _ => started.complete(()) *> IO.never
                 )
      _ <- Sessions.pooled(harness.database.config).use { sessions =>
             val worker = IngestWorker.instance(sessions, blocking, "worker-1")
             for {
               fiber <- worker.runOnce.start
               _     <- started.get
               _     <- fiber.cancel
             } yield ()
           }
      row <- harness.one(
               sql"SELECT status, attempts, claimed_by FROM ingest_job"
                 .query(text *: int4 *: text.opt)
             )
    } yield expect.all(row._1 == "queued", row._2 == 0, row._3.isEmpty)
  }

  test("runOnce stops early on the next heartbeat if another worker took over the claim") {
    for {
      harness   <- IngestHarness.create("worker_claim_lost")
      _         <- enqueue(harness, "7" * 40)
      seenCalls <- Ref.of[IO, Int](0)
      observing  = ObservingObjectStore(
                    harness.objects,
                    onPut = key =>
                      IO.whenA(key.contains("/sources/")) {
                        seenCalls.updateAndGet(_ + 1).flatMap { n =>
                          // On the 5th document (before the 10th triggers updateProgress),
                          // simulate the job being reaped and reclaimed by another worker.
                          IO.whenA(n == 5) {
                            Sessions.single(harness.database.config).use { session =>
                              session
                                .execute(
                                  sql"""UPDATE ingest_job
                                            SET claimed_by = 'worker-2', attempts = attempts + 1""".command
                                )
                                .void
                            }
                          }
                        }
                      }
                  )
      claimed   <- run(harness, Some(observing))
      totalPuts <- seenCalls.get
      row       <- harness.one(
               sql"SELECT status, claimed_by, attempts FROM ingest_job"
                 .query(text *: text.opt *: int4)
             )
    } yield expect.all(
      claimed,
      totalPuts == 10,
      row == ("running", Some("worker-2"), 2)
    )
  }

  test("a job that lands is one summary line, naming the job, and one measurement") {
    for {
      harness           <- IngestHarness.create("worker_summary")
      _                 <- enqueue(harness, commitSha)
      (outcomes, lines) <- observed(harness, "worker-summary")
    } yield {
      val summary = lines.find(_.getFormattedMessage.startsWith("Ingest job"))
      val fields  = summary.fold(Map.empty[String, String])(_.getMDCPropertyMap.asScala.toMap)
      expect.all(
        outcomes.collect { case JobOutcome.Ready(s) => s.documents } == List(26),
        clue(summary.map(_.getFormattedMessage)).exists(_.contains("documents=26")),
        fields.get("job_id").nonEmpty,
        fields.get("upload_id").nonEmpty,
        fields.get("repo").contains("acme/common"),
        fields.get("commit").contains(commitSha),
        fields.get("attempt").contains("1")
      )
    }
  }

  test("a job that fails for good says so in its summary and its measurement") {
    for {
      harness           <- IngestHarness.create("worker_summary_failed")
      _                 <- enqueue(harness, "3" * 40, ByteVector.encodeAscii("not an index").toOption.get)
      (outcomes, lines) <- observed(harness, "worker-summary-failed")
    } yield {
      val summary = lines.find(_.getFormattedMessage.startsWith("Ingest job"))
      expect.all(
        outcomes.collect { case JobOutcome.Failed(_, permanent, requeued) =>
          (permanent, requeued)
        } ==
          List((true, false)),
        clue(summary.map(_.getFormattedMessage)).exists(_.contains("failed permanently")),
        summary.exists(_.getLevel == ch.qos.logback.classic.Level.WARN)
      )
    }
  }

  /** One `runOnce` by a worker named `workerId`, with what it measured and the lines it
    * logged. Lines are told apart by worker, since this suite's tests run side by side.
    */
  private def observed(
      harness: IngestHarness,
      workerId: String
  ): IO[(List[JobOutcome], List[ILoggingEvent])] =
    for {
      context  <- LogContext.instance(Tracer.noop[IO])
      outcomes <- Ref[IO].of(List.empty[JobOutcome])
      metrics   = new JobMetrics {
                  override def record(outcome: JobOutcome, took: FiniteDuration): IO[Unit] =
                    outcomes.update(_ :+ outcome)
                }
      lines <- captured("horizon.ingest.IngestWorker")(
                 Sessions
                   .pooled(harness.database.config)
                   .use(sessions =>
                     IngestWorker
                       .instance(
                         sessions,
                         harness.objects,
                         workerId,
                         context = context,
                         metrics = metrics
                       )
                       .runOnce
                   )
               )
      landed <- outcomes.get
    } yield (landed, lines.filter(_.getMDCPropertyMap.get("worker") == workerId))

  private def captured(name: String)(io: IO[?]): IO[List[ILoggingEvent]] =
    Resource
      .make(IO {
        val logger   = LoggerFactory.getLogger(name).asInstanceOf[Logger]
        val appender = ListAppender[ILoggingEvent]()
        appender.setContext(LoggerFactory.getILoggerFactory.asInstanceOf[LoggerContext])
        appender.start()
        logger.addAppender(appender)
        (logger, appender)
      }) { case (logger, appender) => IO(logger.detachAppender(appender)).void }
      .use { case (_, appender) => io *> IO(appender.list.asScala.toList) }

  private def run(harness: IngestHarness, objects: Option[ObjectStore[IO]] = None): IO[Boolean] =
    Sessions
      .pooled(harness.database.config)
      .use(sessions =>
        IngestWorker.instance(sessions, objects.getOrElse(harness.objects), "worker-1").runOnce
      )

  private def enqueue(
      harness: IngestHarness,
      commitSha: String,
      bytes: ByteVector = rawIndex,
      fromProtectedRef: Boolean = false,
      dependencies: Option[Vector[ResolvedDependency]] = None,
      tools: Vector[ToolInfo] = Vector.empty,
      untrackedPaths: Option[Vector[String]] = None,
      aliases: Vector[PackageAlias] = Vector.empty,
      ref: String = "refs/heads/main",
      kind: SnapshotKind = SnapshotKind.BranchHead
  ): IO[Unit] =
    Sessions.single(harness.database.config).use { session =>
      val uploads = IndexUploads.sql(session, harness.objects)
      for {
        created <- uploads.create(
                     repo,
                     commitSha,
                     ref,
                     kind,
                     bytes.size,
                     15.minutes,
                     fromProtectedRef,
                     dependencies,
                     untrackedPaths,
                     tools,
                     aliases
                   )
        // A release's raw upload is kept for good, under a prefix of its own (spec §3).
        retention =
          if kind == SnapshotKind.Release then RawUploadRetention.Permanent
          else RawUploadRetention.Expiring
        _ <- harness.objects.put(ObjectKeys.rawUpload(retention, created.id.value), bytes)
        _ <- uploads.finalize(created.id)
      } yield ()
    }
}
