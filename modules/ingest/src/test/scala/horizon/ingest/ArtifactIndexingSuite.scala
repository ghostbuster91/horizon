package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import scodec.bits.ByteVector
import skunk.Session
import weaver.SimpleIOSuite

import horizon.db.*
import horizon.db.Jdbc.*
import horizon.objects.{ObjectKeys, RawUploadRetention}

/** The queue between an admin's approval and an indexer (ADR 0037), as behaviour: what
  * gets a job without anyone filing one, who holds it and for how long, and what an
  * indexed version has to lose before it is indexed again.
  *
  * Each test has its own database, as the other queue suites do.
  */
object ArtifactIndexingSuite extends SimpleIOSuite {

  private val guava = MavenArtifact("com.google.guava", "guava")
  private val junit = MavenArtifact("junit", "junit")
  private val Lease = 10.minutes

  pureTest("coordinates are read off a package name, and only a Maven one") {
    expect.all(
      MavenArtifact.fromPackageName("maven/com.google.guava/guava") == Some(guava),
      MavenArtifact.fromPackageName("jdk") == None,
      MavenArtifact.fromPackageName("maven/only-a-group") == None,
      MavenArtifact.fromPackageName("maven/a/b/c") == None,
      guava.repoOrg == "maven:com.google.guava",
      guava.repoName == "guava",
      MavenArtifact.of("org.typelevel", "cats-core_3").isRight,
      MavenArtifact.of("../etc", "passwd").isLeft,
      MavenArtifact.of("com.acme", "a b").isLeft
    )
  }

  pureTest("a version's state comes from its approval, its job and its ingest job") {
    import ArtifactIndexing.state
    val ingested = Some(IngestOutcome(JobStatus.Ready, None, hasSnapshot = true))
    val gone     = Some(IngestOutcome(JobStatus.Ready, None, hasSnapshot = false))
    val broken   = Some(IngestOutcome(JobStatus.Failed, Some("malformed index"), false))
    expect.all(
      state(approved = false, Some(ArtifactJobStatus.Failed), Some("x"), None) ==
        (ArtifactState.NotApproved, None),
      state(approved = true, None, None, None) == (ArtifactState.Queued, None),
      state(approved = true, Some(ArtifactJobStatus.Running), None, None) ==
        (ArtifactState.Indexing, None),
      state(
        approved = true,
        Some(ArtifactJobStatus.Running),
        None,
        None,
        leaseExpired = true,
        attempts = 1
      ) == (ArtifactState.Queued, None),
      state(
        approved = true,
        Some(ArtifactJobStatus.Running),
        None,
        None,
        leaseExpired = true,
        attempts = ArtifactIndexing.MaxAttempts
      ) == (
        ArtifactState.Failed,
        Some(ArtifactIndexing.silentFailureDetail(ArtifactIndexing.MaxAttempts))
      ),
      state(approved = true, Some(ArtifactJobStatus.Unsupported), Some("no sources"), None) ==
        (ArtifactState.Unsupported, Some("no sources")),
      state(
        approved = true,
        Some(ArtifactJobStatus.Uploaded),
        None,
        Some(IngestOutcome(JobStatus.Running, None, false))
      ) == (ArtifactState.Ingesting, None),
      state(approved = true, Some(ArtifactJobStatus.Uploaded), None, broken) ==
        (ArtifactState.Failed, Some("malformed index")),
      // Still listed as unprovided with its snapshot there: it defines nothing we asked for.
      state(approved = true, Some(ArtifactJobStatus.Uploaded), None, ingested) ==
        (ArtifactState.Failed, Some(ArtifactIndexing.NothingUnderCoordinates)),
      state(approved = true, Some(ArtifactJobStatus.Uploaded), None, gone) ==
        (ArtifactState.Queued, None)
    )
  }

  test("a library nobody approved is listed and never claimed") {
    for {
      harness <- IngestHarness.create("artifact_unapproved")
      token    = seed(harness)(_.uses(guava, "33.0.0-jre"))
      claimed <- claim(harness, token)
      listed  <- withQueue(harness)(_.unindexed(None))
    } yield expect.all(
      claimed.isEmpty,
      listed.map(v => (v.artifact, v.version, v.state, v.consumerRepos)) ==
        List((guava, "33.0.0-jre", ArtifactState.NotApproved, 1))
    )
  }

  test("an approval covers the versions in use, and the ones code moves to later") {
    for {
      harness <- IngestHarness.create("artifact_standing")
      token    = seed(harness)(_.uses(guava, "33.0.0-jre"))
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      first   <- claim(harness, token)
      _        = seed(harness)(_.uses(guava, "33.4.0-jre"))
      second  <- claim(harness, token)
      third   <- claim(harness, token)
    } yield expect.all(
      first.map(c => (c.artifact, c.version, c.attempts)) == Some((guava, "33.0.0-jre", 1)),
      second.map(_.version) == Some("33.4.0-jre"),
      third.isEmpty
    )
  }

  // ADR 0052: approving an artifact approves its other builds.

  private val cats3   = MavenArtifact("org.typelevel", "cats-core_3")
  private val catsJs  = MavenArtifact("org.typelevel", "cats-core_sjs1_3")
  private val cats213 = MavenArtifact("org.typelevel", "cats-core_2.13")

  test("expanding an approval approves the library's other builds, by whoever approved it") {
    for {
      harness <- IngestHarness.create("artifact_builds")
      token    = seed(harness)(_.uses(cats3, "2.13.0"))
      _        = seed(harness)(_.uses(catsJs, "2.13.0"))
      _       <- withQueue(harness)(_.approve(cats3, "octocat"))
      pending <- withQueue(harness)(_.unexpanded(10))
      made    <- withQueue(harness)(
                _.expand(
                  cats3,
                  Some("cats-core"),
                  // What the repository listed: the artifact itself, two other builds, and
                  // two names that are not builds of it, which an indexer must not be able
                  // to have approved.
                  List(
                    "cats-core_3",
                    "cats-core_sjs1_3",
                    "cats-core_2.13",
                    "cats-effect_3",
                    "guava"
                  )
                )
              )
      after     <- withQueue(harness)(_.unexpanded(10))
      approvals <- withQueue(harness)(_.approvals)
      builds    <- withQueue(harness)(_.otherBuilds(cats3))
      // Asked again, it approves nothing more.
      again  <- withQueue(harness)(_.expand(cats3, Some("cats-core"), List("cats-core_sjs1_3")))
      first  <- claim(harness, token)
      second <- claim(harness, token)
    } yield expect.all(
      pending == List(cats3),
      made == 2,
      after.isEmpty,
      approvals.map(a => (a.artifact, a.approvedBy)) ==
        List((cats213, "octocat"), (cats3, "octocat"), (catsJs, "octocat")),
      builds == List(cats213, catsJs),
      again == 0,
      // The build indexed code uses is a job like any other, with nobody's approval of its own.
      Set(first, second).flatten.map(_.artifact) == Set(cats3, catsJs)
    )
  }

  test("an artifact that is nobody's build is only marked as asked about") {
    for {
      harness <- IngestHarness.create("artifact_no_builds")
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      made    <- withQueue(harness)(_.expand(guava, None, Nil))
      // A base the artifact's own name does not start with is not its base.
      _         <- withQueue(harness)(_.approve(junit, "octocat"))
      wrong     <- withQueue(harness)(_.expand(junit, Some("cats-core"), List("cats-core_3")))
      revoked   <- withQueue(harness)(_.expand(cats3, Some("cats-core"), List("cats-core_2.13")))
      after     <- withQueue(harness)(_.unexpanded(10))
      approvals <- withQueue(harness)(_.approvals)
      builds    <- withQueue(harness)(_.otherBuilds(guava))
    } yield expect.all(
      made == 0,
      wrong == 0,
      // Not approved, or no longer: nothing is approved on its account.
      revoked == 0,
      after.isEmpty,
      approvals.map(_.artifact) == List(guava, junit),
      builds.isEmpty
    )
  }

  test("an approval of one artifact claims nothing of another, and the JDK is no artifact") {
    for {
      harness <- IngestHarness.create("artifact_others")
      token    = seed(harness) { rows =>
                rows.uses(junit, "4.13.2")
                rows.usesPackage("jdk", "21")
              }
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      claimed <- claim(harness, token)
      listed  <- withQueue(harness)(_.unindexed(None))
    } yield expect.all(claimed.isEmpty, listed.map(_.artifact) == List(junit))
  }

  test("indexers asking at once never get the same job") {
    val versions = (1 to 5).map(n => s"$n.0.0").toList
    for {
      harness <- IngestHarness.create("artifact_concurrent")
      token    = seed(harness)(rows => versions.foreach(rows.uses(guava, _)))
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      claims  <- Sessions.pooled(harness.database.config).use { sessions =>
                  List
                    .fill(versions.size + 2)(
                      sessions.use(ArtifactIndexing.sql(_).claim(token, Lease))
                    )
                    .parSequence
                }
    } yield expect.all(
      claims.flatten.map(_.version).sorted == versions,
      claims.flatten.map(_.id).distinct.size == versions.size
    )
  }

  test("a lease that runs out gives the job to the next indexer, and the first loses it") {
    for {
      harness <- IngestHarness.create("artifact_lease")
      token    = seed(harness)(_.uses(guava, "33.0.0-jre"))
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      first   <- claim(harness, token, lease = Duration.Zero).map(_.getOrElse(unexpected("no claim")))
      second  <- claim(harness, token).map(_.getOrElse(unexpected("the job was not taken over")))
      late    <- withQueue(harness)(_.uploaded(first.id, token))
      stale   <- withQueue(harness)(_.held(first.id, token))
      held    <- withQueue(harness)(_.held(second.id, token))
    } yield expect.all(
      second.id != first.id,
      second.attempts == 2,
      !late,
      stale.isEmpty,
      held.map(_.id) == Some(second.id)
    )
  }

  test("a claim is the token's that made it") {
    for {
      harness <- IngestHarness.create("artifact_token")
      token    = seed(harness)(_.uses(guava, "33.0.0-jre"))
      other    = harness.database.withConnection(indexerToken(_, "other"))
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      made    <- claim(harness, token).map(_.getOrElse(unexpected("no claim")))
      theirs  <- withQueue(harness)(_.held(made.id, other))
      done    <- withQueue(harness)(_.uploaded(made.id, other))
    } yield expect.all(theirs.isEmpty, !done)
  }

  test("a job whose indexers keep going quiet is given up on") {
    for {
      harness <- IngestHarness.create("artifact_silent")
      token    = seed(harness)(_.uses(guava, "33.0.0-jre"))
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      taken   <- claim(harness, token, lease = Duration.Zero)
                 .replicateA(ArtifactIndexing.MaxAttempts)
      after  <- claim(harness, token)
      listed <- withQueue(harness)(_.unindexed(None))
    } yield expect.all(
      taken.forall(_.isDefined),
      after.isEmpty,
      listed.map(_.state) == List(ArtifactState.Failed),
      listed.flatMap(_.detail).exists(_.contains("stopped answering"))
    )
  }

  test("an indexer's retry goes back to the queue until its attempts run out") {
    for {
      harness <- IngestHarness.create("artifact_retry")
      token    = seed(harness)(_.uses(guava, "33.0.0-jre"))
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      states  <- List.range(0, ArtifactIndexing.MaxAttempts).traverse { _ =>
                  for {
                    made <- claim(harness, token).map(_.getOrElse(unexpected("no claim")))
                    _    <- withQueue(harness)(
                           _.giveUp(
                             made.id,
                             token,
                             ArtifactOutcome.Retry,
                             "connection reset",
                             retryBackoff = Duration.Zero
                           )
                         )
                    listed <- withQueue(harness)(_.unindexed(None))
                  } yield listed.map(v => (v.state, v.detail))
                }
      after <- claim(harness, token)
    } yield expect.all(
      states.init.forall(_ == List((ArtifactState.Queued, None))),
      states.last == List((ArtifactState.Failed, Some("connection reset"))),
      after.isEmpty
    )
  }

  test("a retried job waits for its backoff before another claim can take it") {
    for {
      harness <- IngestHarness.create("artifact_retry_backoff")
      token    = seed(harness)(_.uses(guava, "33.0.0-jre"))
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      made    <- claim(harness, token).map(_.getOrElse(unexpected("no claim")))
      _       <- withQueue(harness)(
             _.giveUp(made.id, token, ArtifactOutcome.Retry, "503", retryBackoff = 10.minutes)
           )
      tooSoon <- claim(harness, token)
    } yield expect(tooSoon.isEmpty)
  }

  test(
    "an expired running job is not reclaimed if its package was provided since, and does not show as indexing"
  ) {
    for {
      harness <- IngestHarness.create("artifact_expired_provided")
      token    = seed(harness) { rows =>
                rows.uses(guava, "33.0.0-jre")
                rows.uses(junit, "4.13.2")
              }
      _           <- withQueue(harness)(_.approve(guava, "octocat"))
      _           <- withQueue(harness)(_.approve(junit, "octocat"))
      _           <- claim(harness, token, lease = Duration.Zero)
      _           <- claim(harness, token, lease = Duration.Zero)
      expiredList <- withQueue(harness)(_.unindexed(None))
      _            = harness.database.withConnection { connection =>
            val rows     = Rows(connection)
            val repo     = rows.repo("maven:com.google.guava", "guava")
            val snapshot = rows.snapshot(repo, Rows.sha(7), kind = "release", status = "ready")
            rows.provides(packageId(connection, guava, "33.0.0-jre"), snapshot)
          }
      next <- claim(harness, token)
      done <- claim(harness, token)
    } yield expect.all(
      // Before any indexer polls again, an expired lease shows as queued rather than stuck indexing.
      expiredList.map(_.state).forall(_ == ArtifactState.Queued),
      // guava was provided while its lease was expired, so only junit is reclaimed.
      next.map(_.artifact) == Some(junit),
      done.isEmpty
    )
  }

  test("what cannot be indexed ends there, until an admin retries it") {
    for {
      harness <- IngestHarness.create("artifact_unsupported")
      token    = seed(harness)(_.uses(guava, "33.0.0-jre"))
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      made    <- claim(harness, token).map(_.getOrElse(unexpected("no claim")))
      _       <- withQueue(harness)(
             _.giveUp(made.id, token, ArtifactOutcome.Unsupported, "no sources jar")
           )
      ended   <- withQueue(harness)(_.unindexed(None))
      none    <- claim(harness, token)
      retried <- withQueue(harness)(_.retry(guava, "33.0.0-jre"))
      again   <- claim(harness, token)
    } yield expect.all(
      ended.map(v => (v.state, v.detail)) ==
        List((ArtifactState.Unsupported, Some("no sources jar"))),
      none.isEmpty,
      retried,
      // An admin's retry is a new start, not a fourth attempt.
      again.map(_.attempts) == Some(1)
    )
  }

  test("revoking an approval takes what is waiting out of the queue") {
    for {
      harness <- IngestHarness.create("artifact_revoke")
      token    = seed(harness) { rows =>
                rows.uses(guava, "33.0.0-jre")
                rows.uses(guava, "33.4.0-jre")
              }
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      held    <- claim(harness, token).map(_.getOrElse(unexpected("no claim")))
      revoked <- withQueue(harness)(_.revoke(guava))
      again   <- withQueue(harness)(_.revoke(guava))
      next    <- claim(harness, token)
      // The job an indexer already holds runs to its end.
      finished <- withQueue(harness)(_.uploaded(held.id, token))
      listed   <- withQueue(harness)(_.approvals)
    } yield expect.all(revoked, !again, next.isEmpty, finished, listed.isEmpty)
  }

  test("a version provided since is no longer anyone's job") {
    for {
      harness <- IngestHarness.create("artifact_provided")
      token    = seed(harness)(_.uses(guava, "33.0.0-jre"))
      _       <- withQueue(harness)(_.approve(guava, "octocat"))
      _        = harness.database.withConnection { connection =>
            val rows     = Rows(connection)
            val repo     = rows.repo("maven:com.google.guava", "guava")
            val snapshot = rows.snapshot(repo, Rows.sha(9), kind = "release", status = "ready")
            rows.provides(packageId(connection, guava, "33.0.0-jre"), snapshot)
          }
      claimed <- claim(harness, token)
      listed  <- withQueue(harness)(_.unindexed(None))
    } yield expect.all(claimed.isEmpty, listed.isEmpty)
  }

  test("an indexed version is indexed again only once its snapshot has been collected") {
    for {
      harness      <- IngestHarness.create("artifact_collected")
      token         = seed(harness)(_.uses(guava, "33.0.0-jre"))
      _            <- withQueue(harness)(_.approve(guava, "octocat"))
      made         <- claim(harness, token).map(_.getOrElse(unexpected("no claim")))
      upload       <- withSession(harness)(finalizedUpload(harness, _, guava, "33.0.0-jre"))
      _            <- withQueue(harness)(_.uploading(made.id, token, upload))
      known        <- withQueue(harness)(_.uploadOf(made.id, token))
      _            <- withQueue(harness)(_.uploaded(made.id, token))
      waiting      <- withQueue(harness)(_.unindexed(None))
      retryRunning <- withQueue(harness)(_.retry(guava, "33.0.0-jre"))
      during       <- claim(harness, token)
      // Ingested, and its snapshot is there but provides nothing under the coordinates:
      // indexing it again would change nothing.
      _ = harness.database.withConnection { connection =>
            val rows     = Rows(connection)
            val repo     = rows.repo("maven:com.google.guava", "guava-snapshot")
            val snapshot = rows.snapshot(repo, Rows.sha(8), kind = "release", status = "ready")
            val _        = connection.exec(
              "UPDATE ingest_job SET status = 'ready', snapshot_id = ?",
              snapshot
            )
          }
      empty <- withQueue(harness)(_.unindexed(None))
      still <- claim(harness, token)
      // The release GC drops the snapshot; the ingest job outlives it with a null.
      _      = harness.database.withConnection(_.exec("DELETE FROM snapshot WHERE kind = 'release'"))
      again <- claim(harness, token)
    } yield expect.all(
      known == Some(upload),
      waiting.map(_.state) == List(ArtifactState.Ingesting),
      // While ingest is still queued/running, retry refuses to reset the job.
      !retryRunning,
      during.isEmpty,
      empty.map(v => (v.state, v.detail)) ==
        List((ArtifactState.Failed, Some(ArtifactIndexing.NothingUnderCoordinates))),
      still.isEmpty,
      again.map(c => (c.version, c.attempts)) == Some(("33.0.0-jre", 1))
    )
  }

  test("the list is the most used first, and can be narrowed by name") {
    for {
      harness <- IngestHarness.create("artifact_list")
      _        = harness.database.withConnection { connection =>
            val rows    = Rows(connection)
            val first   = rows.snapshot(rows.repo("acme", "one"), Rows.sha(1), status = "ready")
            val second  = rows.snapshot(rows.repo("acme", "two"), Rows.sha(2), status = "ready")
            val popular = rows.pkg(guava.packageName, "33.0.0-jre")
            rows.consumes(popular, first)
            rows.consumes(popular, second)
            rows.consumes(rows.pkg(junit.packageName, "4.13.2"), first)
          }
      all     <- withQueue(harness)(_.unindexed(None))
      narrow  <- withQueue(harness)(_.unindexed(Some("JUnit")))
      literal <- withQueue(harness)(_.unindexed(Some("%")))
    } yield expect.all(
      all.map(v => (v.artifact, v.consumerRepos)) == List((guava, 2), (junit, 1)),
      narrow.map(_.artifact) == List(junit),
      literal.isEmpty
    )
  }

  // ---- fixtures ----

  private final class Seeding(connection: java.sql.Connection) {
    private val rows = Rows(connection)

    private lazy val consumer: Long =
      connection
        .query("SELECT id FROM snapshot WHERE ref = 'refs/heads/main' LIMIT 1")(_.getLong(1))
        .headOption
        .getOrElse(rows.snapshot(rows.repo("acme", "service"), Rows.sha(1), status = "ready"))

    def uses(artifact: MavenArtifact, version: String): Unit =
      usesPackage(artifact.packageName, version)

    def usesPackage(name: String, version: String): Unit =
      rows.consumes(rows.pkg(name, version), consumer)
  }

  /** Runs `fill` against the database and returns an indexer token to claim with. */
  private def seed(harness: IngestHarness)(fill: Seeding => Unit): Long =
    harness.database.withConnection { connection =>
      fill(Seeding(connection))
      connection
        .query("SELECT id FROM upload_token WHERE name = 'indexer'")(_.getLong(1))
        .headOption
        .getOrElse(indexerToken(connection, "indexer"))
    }

  private def indexerToken(connection: java.sql.Connection, name: String): Long = {
    val lookup = java.security.MessageDigest.getInstance("SHA-256").digest(name.getBytes)
    connection.insertId(
      """INSERT INTO upload_token (name, token_lookup, token_salt, token_hash, scope)
         VALUES (?, ?, ?, ?, 'artifacts') RETURNING id""",
      name,
      lookup,
      Array.fill[Byte](16)(1),
      Array.fill[Byte](32)(2)
    )
  }

  private def packageId(
      connection: java.sql.Connection,
      artifact: MavenArtifact,
      version: String
  ): Long =
    connection
      .query(
        "SELECT id FROM package WHERE name = ? AND version = ?",
        artifact.packageName,
        version
      )(
        _.getLong(1)
      )
      .headOption
      .getOrElse(unexpected(s"no package ${artifact.render}:$version"))

  private val bytes = ByteVector.encodeUtf8("index").getOrElse(unexpected("could not encode"))

  /** An upload of this version, finalized into an ingest job, as an indexer would leave it. */
  private def finalizedUpload(
      harness: IngestHarness,
      session: Session[IO],
      artifact: MavenArtifact,
      version: String
  ): IO[UploadId] = {
    val uploads = IndexUploads.sql(session, harness.objects)
    for {
      created <- uploads.create(
                   artifact.repo,
                   "a" * 40,
                   MavenArtifact.ref(version),
                   SnapshotKind.Release,
                   bytes.size,
                   15.minutes
                 )
      _ <- harness.objects.put(
             ObjectKeys.rawUpload(RawUploadRetention.Permanent, created.id.value),
             bytes
           )
      result <- uploads.finalize(created.id)
      _      <- IO.raiseWhen(result.isLeft)(IllegalStateException(s"not finalized: $result"))
    } yield created.id
  }

  private def claim(
      harness: IngestHarness,
      token: Long,
      lease: FiniteDuration = Lease
  ): IO[Option[ArtifactClaim]] =
    withQueue(harness)(_.claim(token, lease))

  private def withQueue[A](harness: IngestHarness)(use: ArtifactIndexing => IO[A]): IO[A] =
    withSession(harness)(session => use(ArtifactIndexing.sql(session)))

  private def withSession[A](harness: IngestHarness)(use: Session[IO] => IO[A]): IO[A] =
    Sessions.single(harness.database.config).use(use)
}
