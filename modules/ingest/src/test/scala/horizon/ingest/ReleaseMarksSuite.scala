package horizon.ingest

import cats.effect.IO
import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite

import horizon.db.*
import horizon.scip.RepoId
import horizon.scip.index.{ScipDocument, ScipOccurrence, ScipRange}

/** `markRelease` against a real database (ADR 0050 decision 4): a job says that a commit's
  * snapshot is a release, and the snapshot's own index has to back it.
  */
object ReleaseMarksSuite extends SimpleIOSuite {

  private val tag = "refs/tags/v2.0.0"

  private def defining(symbols: String*): Vector[ScipDocument] =
    Vector(
      ScipDocument(
        relativePath = "src/Lib.java",
        language = Some("java"),
        occurrences = symbols.toVector.zipWithIndex.map { (symbol, line) =>
          ScipOccurrence(ScipRange(line, 0, line, 3), symbol, ScipOccurrence.DefinitionRole, None)
        },
        symbols = Vector.empty,
        text = None
      )
    )

  private val core = "scip-java maven maven/com.acme/core 2.0.0 com/acme/Core#"
  private val util = "scip-java maven maven/com.acme/util 1.4.0 com/acme/Util#"

  private val both: List[(String, String)] =
    List("maven/com.acme/core" -> "2.0.0", "maven/com.acme/util" -> "1.4.0")

  private def mark(
      harness: IngestHarness,
      claim: ReleaseClaim,
      commit: String = "1" * 40,
      to: String = tag,
      defaultBranchOnly: Boolean = false
  ): IO[Boolean] =
    Sessions.single(harness.database.config).use { session =>
      session
        .unique(sql"SELECT id FROM repo".query(Codecs.repoId))
        .flatMap((repo: RepoId) =>
          ReleaseMarks.sql(session).mark(repo, commit, to, claim, defaultBranchOnly)
        )
    }

  private def rows(harness: IngestHarness): IO[List[(String, String, Option[String], String)]] =
    harness.query(
      sql"SELECT ref, kind, release_ref, status FROM snapshot ORDER BY id"
        .query(text *: text *: text.opt *: text)
    )

  test("a head that provides every listed package at its version is marked, once") {
    for {
      harness <- IngestHarness.create("mark_packages")
      _       <- harness.ingest(IngestHarness.request(), defining(core, util))
      marked  <- mark(harness, ReleaseClaim.Packages(both))
      again   <- mark(harness, ReleaseClaim.Packages(both))
      after   <- rows(harness)
    } yield expect.all(
      marked,
      // It already is that tag's release.
      again,
      after == List(("refs/heads/main", "branch_head", Some(tag), "ready"))
    )
  }

  test("a mark is refused when the index carries another version, or nothing was listed") {
    // The branch's job ran before the version was set: the tag's job has to upload.
    for {
      harness <- IngestHarness.create("mark_refused")
      _       <- harness.ingest(IngestHarness.request(), defining(core, util))
      wrong   <- mark(
                 harness,
                 ReleaseClaim.Packages(List("maven/com.acme/core" -> "2.0.1"))
               )
      unknown <- mark(harness, ReleaseClaim.Packages(List("maven/com.acme/other" -> "2.0.0")))
      empty   <- mark(harness, ReleaseClaim.Packages(Nil))
      // The short form asks for one version across everything it provides.
      mixed   <- mark(harness, ReleaseClaim.Version("2.0.0"))
      missing <- mark(harness, ReleaseClaim.Packages(both), commit = "9" * 40)
      after   <- rows(harness)
    } yield expect.all(
      !wrong,
      !unknown,
      !empty,
      !mixed,
      !missing,
      after == List(("refs/heads/main", "branch_head", None, "ready"))
    )
  }

  test("the short form marks a snapshot whose packages all carry the version") {
    for {
      harness <- IngestHarness.create("mark_version")
      _       <- harness.ingest(IngestHarness.request(), defining(core))
      marked  <- mark(harness, ReleaseClaim.Version("2.0.0"))
      after   <- rows(harness)
      // A snapshot that provides nothing has nothing a version could be checked against.
      _      <- harness.ingest(IngestHarness.request(commitSha = "2" * 40), defining())
      hollow <- mark(harness, ReleaseClaim.Version("2.0.0"), commit = "2" * 40, to = "refs/tags/x")
    } yield expect.all(
      marked,
      after == List(("refs/heads/main", "branch_head", Some(tag), "ready")),
      !hollow
    )
  }

  test(
    "a pull request's snapshot is never marked, and the default branch's job marks only its own head"
  ) {
    for {
      harness <- IngestHarness.create("mark_who")
      _       <- harness.ingest(IngestHarness.request(ref = "refs/pull/7/merge"), defining(core))
      pull    <- mark(harness, ReleaseClaim.Version("2.0.0"))
      _       <- harness.ingest(
             IngestHarness.request(commitSha = "2" * 40, ref = "refs/heads/feature"),
             defining(core)
           )
      fromDefault <- mark(
                       harness,
                       ReleaseClaim.Version("2.0.0"),
                       commit = "2" * 40,
                       defaultBranchOnly = true
                     )
      // The tag's own job may mark any branch's head.
      fromTag <- mark(harness, ReleaseClaim.Version("2.0.0"), commit = "2" * 40)
      after   <- rows(harness)
    } yield expect.all(
      !pull,
      !fromDefault,
      fromTag,
      after == List(
        ("refs/pull/7/merge", "branch_head", None, "ready"),
        ("refs/heads/feature", "branch_head", Some(tag), "ready")
      )
    )
  }

  test("marking a tag's new commit takes the tag from whatever held it") {
    for {
      harness <- IngestHarness.create("mark_moves")
      _       <- harness.ingest(
             IngestHarness.request(kind = SnapshotKind.Release, ref = tag),
             defining(core)
           )
      _ <- harness.ingest(IngestHarness.request(commitSha = "2" * 40), defining(core))
      _ <- harness.ingest(
             IngestHarness.request(commitSha = "3" * 40, ref = "refs/heads/feature"),
             defining(core)
           )
      first  <- mark(harness, ReleaseClaim.Version("2.0.0"), commit = "2" * 40)
      second <- mark(harness, ReleaseClaim.Version("2.0.0"), commit = "3" * 40)
      after  <- rows(harness)
    } yield expect.all(
      first,
      second,
      after == List(
        (tag, "release", None, "superseded"),
        ("refs/heads/main", "branch_head", None, "ready"),
        ("refs/heads/feature", "branch_head", Some(tag), "ready")
      )
    )
  }
}
