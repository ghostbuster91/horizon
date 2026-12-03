package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.IO
import skunk.Session
import weaver.SimpleIOSuite

import horizon.db.*

/** Who may write `repo.visibility`, and in which direction (ADR 0021): GHE's webhook only
  * ever hides, an upload's handshake records whatever GHE answered, and ingest leaves it
  * alone. Against a real Postgres, since the rule lives in SQL.
  */
object RepoVisibilitySuite extends SimpleIOSuite {

  import Jdbc.*

  private def seeded(name: String)(repos: (String, String)*): IO[IngestHarness] =
    IngestHarness.create(name).flatTap { harness =>
      IO(harness.database.withConnection { connection =>
        repos.foreach((repo, visibility) => Rows(connection).repo("Acme", repo, visibility))
      })
    }

  private def session[A](harness: IngestHarness)(use: Session[IO] => IO[A]): IO[A] =
    Sessions.single(harness.database.config).use(use)

  private def visibilityOf(harness: IngestHarness, repo: String): IO[String] =
    IO(
      harness.database.withConnection(
        _.queryOne("SELECT visibility FROM repo WHERE ghe_name = ?", repo)(_.getString(1))
      )
    )

  private def coordinates(repo: String, visibility: Visibility): RepoCoordinates =
    RepoCoordinates(org = "acme", name = repo, defaultBranch = "main", visibility = visibility)

  test("tighten records a more hidden visibility and says what it replaced") {
    for {
      harness <- seeded("visibility_tighten")("open" -> "public", "shared" -> "internal")
      // Names match as GHE compares them, whatever case the row or the delivery spells.
      first  <- session(harness)(RepoVisibility.sql(_).tighten("ACME", "Open", Visibility.Internal))
      second <-
        session(harness)(RepoVisibility.sql(_).tighten("acme", "shared", Visibility.Private))
      open   <- visibilityOf(harness, "open")
      shared <- visibilityOf(harness, "shared")
    } yield expect.all(
      first == Some(VisibilityChange("Acme/open", Visibility.Public, Visibility.Internal)),
      second == Some(VisibilityChange("Acme/shared", Visibility.Internal, Visibility.Private)),
      open == "internal",
      shared == "private"
    )
  }

  test("tighten never exposes: a looser or equal answer changes nothing") {
    for {
      harness    <- seeded("visibility_never_loosen")("secret" -> "private", "shared" -> "internal")
      looser     <- session(harness)(RepoVisibility.sql(_).tighten("acme", "secret", Visibility.Public))
      toInternal <-
        session(harness)(RepoVisibility.sql(_).tighten("acme", "secret", Visibility.Internal))
      toPublic <-
        session(harness)(RepoVisibility.sql(_).tighten("acme", "shared", Visibility.Public))
      equal <-
        session(harness)(RepoVisibility.sql(_).tighten("acme", "shared", Visibility.Internal))
      secret <- visibilityOf(harness, "secret")
      shared <- visibilityOf(harness, "shared")
    } yield expect.all(
      looser.isEmpty,
      toInternal.isEmpty,
      toPublic.isEmpty,
      equal.isEmpty,
      secret == "private",
      shared == "internal"
    )
  }

  test("tighten of a repository Horizon never indexed is nothing, and creates no row") {
    for {
      harness <- seeded("visibility_unknown")("shared" -> "internal")
      result  <-
        session(harness)(RepoVisibility.sql(_).tighten("acme", "elsewhere", Visibility.Private))
      rows <- harness.count("repo")
    } yield expect.all(result.isEmpty, rows == 1L)
  }

  test("hide makes a repository private, whatever it was") {
    for {
      harness <- seeded("visibility_hide")("open" -> "public", "secret" -> "private")
      hidden  <- session(harness)(RepoVisibility.sql(_).hide("acme", "open"))
      already <- session(harness)(RepoVisibility.sql(_).hide("acme", "secret"))
      open    <- visibilityOf(harness, "open")
    } yield expect.all(
      hidden == Some(VisibilityChange("Acme/open", Visibility.Public, Visibility.Private)),
      already.isEmpty,
      open == "private"
    )
  }

  test("a row found by GHE's id is tightened and hidden by row, never loosened") {
    for {
      harness <- seeded("visibility_by_row")()
      row     <- session(harness)(
               SnapshotWriter
                 .sql(_, harness.objects)
                 .upsertRepo(
                   coordinates("widgets", Visibility.Internal).copy(gheId = Some(GheRepoId(74L)))
                 )
             )
      looser    <- session(harness)(RepoVisibility.sql(_).tightenRow(row, Visibility.Public))
      tightened <- session(harness)(RepoVisibility.sql(_).tightenRow(row, Visibility.Private))
      again     <- session(harness)(RepoVisibility.sql(_).hideRow(row))
      recorded  <- visibilityOf(harness, "widgets")
    } yield expect.all(
      looser.isEmpty,
      tightened == Some(VisibilityChange("acme/widgets", Visibility.Internal, Visibility.Private)),
      again.isEmpty,
      recorded == "private"
    )
  }

  test(
    "a row that has a GHE id is not reached by name: a delivery naming it is about another repository"
  ) {
    for {
      harness <- seeded("visibility_not_by_name")()
      _       <- session(harness)(
             SnapshotWriter
               .sql(_, harness.objects)
               .upsertRepo(
                 coordinates("widgets", Visibility.Internal).copy(gheId = Some(GheRepoId(74L)))
               )
           )
      tightened <-
        session(harness)(RepoVisibility.sql(_).tighten("acme", "widgets", Visibility.Private))
      hidden   <- session(harness)(RepoVisibility.sql(_).hide("acme", "widgets"))
      recorded <- visibilityOf(harness, "widgets")
    } yield expect.all(tightened.isEmpty, hidden.isEmpty, recorded == "internal")
  }

  test("an upload's handshake records GHE's answer in either direction") {
    def upload(harness: IngestHarness, repo: String, visibility: Visibility, sha: Char): IO[Unit] =
      Sessions.pooled(harness.database.config).use { sessions =>
        IndexUploads
          .instance(sessions, harness.objects)
          .create(
            coordinates(repo, visibility),
            sha.toString * 40,
            "refs/heads/main",
            SnapshotKind.BranchHead,
            "scip-java",
            10,
            15.minutes
          )
          .void
      }
    for {
      harness <- seeded("visibility_upload")("hidden" -> "private", "open" -> "public")
      // What the webhook hid, the next upload brings back.
      _      <- upload(harness, "hidden", Visibility.Internal, '1')
      _      <- upload(harness, "open", Visibility.Private, '2')
      hidden <- visibilityOf(harness, "hidden")
      open   <- visibilityOf(harness, "open")
    } yield expect.all(hidden == "internal", open == "private")
  }

  test("ingest resolves the repository without touching its visibility") {
    for {
      harness <- seeded("visibility_ingest")("widgets" -> "private")
      // The worker read `internal` when it claimed the job; the webhook hid the repository since.
      existing <- session(harness)(
                    SnapshotWriter
                      .sql(_, harness.objects)
                      .resolveRepo(coordinates("Widgets", Visibility.Internal))
                  )
      created <- session(harness)(
                   SnapshotWriter
                     .sql(_, harness.objects)
                     .resolveRepo(coordinates("gadgets", Visibility.Internal))
                 )
      widgets <- visibilityOf(harness, "widgets")
      gadgets <- visibilityOf(harness, "gadgets")
      rows    <- harness.count("repo")
    } yield expect.all(
      widgets == "private",
      gadgets == "internal",
      existing != created,
      rows == 2L
    )
  }
}
