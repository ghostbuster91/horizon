package horizon.ingest

import cats.effect.IO
import skunk.Session
import weaver.SimpleIOSuite

import horizon.db.*
import horizon.scip.RepoId

/** Which `repo` row a GHE repository is (ADR 0023), for every way a name and an id can
  * disagree: a rename the webhook missed, a new repository under an old name, a row that
  * predates ids. Against a real Postgres, since the rule is the statements.
  */
object RepoIdentitySuite extends SimpleIOSuite {

  import Jdbc.*

  private final case class Row(
      id: Long,
      org: String,
      name: String,
      visibility: String,
      gheId: Option[Long]
  ) {
    def fullName: String = s"$org/$name"
  }

  private def rows(harness: IngestHarness): IO[List[Row]] =
    IO(
      harness.database.withConnection(
        _.query("SELECT id, ghe_org, ghe_name, visibility, ghe_repo_id FROM repo ORDER BY id") {
          results =>
            val gheId = results.getLong(5)
            Row(
              results.getLong(1),
              results.getString(2),
              results.getString(3),
              results.getString(4),
              Option.unless(results.wasNull())(gheId)
            )
        }.toList
      )
    )

  private def identity[A](harness: IngestHarness)(use: RepoIdentity => IO[A]): IO[A] =
    Sessions
      .single(harness.database.config)
      .use((session: Session[IO]) => use(RepoIdentity.sql(session)))

  private def repo(
      name: String,
      gheId: Long,
      visibility: Visibility = Visibility.Internal
  ): RepoCoordinates =
    RepoCoordinates("acme", name, "main", visibility, Some(GheRepoId(gheId)))

  /** A row as `horizon repo register` leaves it, or as one that predates ids looks. */
  private def unidentified(harness: IngestHarness, name: String, visibility: String): IO[RepoId] =
    IO(RepoId(harness.database.withConnection(Rows(_).repo("acme", name, visibility))))

  test("a repository Horizon has not seen gets a row with GHE's id") {
    for {
      harness <- IngestHarness.create("identity_new")
      id      <- identity(harness)(_.record(repo("widgets", 74)))
      found   <- rows(harness)
    } yield expect.same(List(Row(id.value, "acme", "widgets", "internal", Some(74L))), found)
  }

  test("the same repository uploads into the same row, whichever way its visibility moved") {
    for {
      harness <- IngestHarness.create("identity_same")
      first   <- identity(harness)(_.record(repo("Widgets", 74, Visibility.Private)))
      second  <- identity(harness)(_.record(repo("widgets", 74, Visibility.Public)))
      found   <- rows(harness)
    } yield expect.all(
      first == second,
      // The row keeps the spelling it was first given.
      found == List(Row(first.value, "acme", "Widgets", "public", Some(74L)))
    )
  }

  test("a renamed repository keeps its row: the upload under the new name finds it by id") {
    for {
      harness <- IngestHarness.create("identity_renamed")
      before  <- identity(harness)(_.record(repo("old-name", 74)))
      after   <- identity(harness)(_.record(repo("new-name", 74)))
      found   <- rows(harness)
    } yield expect.all(
      before == after,
      found == List(Row(before.value, "acme", "new-name", "internal", Some(74L)))
    )
  }

  test("a row with no id yet becomes the repository that first uploads under its name") {
    for {
      harness    <- IngestHarness.create("identity_adopt")
      registered <- unidentified(harness, "widgets", "private")
      uploaded   <- identity(harness)(_.record(repo("widgets", 74)))
      found      <- rows(harness)
    } yield expect.all(
      registered == uploaded,
      found == List(Row(registered.value, "acme", "widgets", "internal", Some(74L)))
    )
  }

  test("a new repository under an old name gets its own row, and the old one is retired") {
    for {
      harness <- IngestHarness.create("identity_reuse")
      // `payments` was private; it is gone from that name, and a new, internal repository has it.
      old   <- identity(harness)(_.record(repo("payments", 74, Visibility.Private)))
      fresh <- identity(harness)(_.record(repo("payments", 99, Visibility.Internal)))
      found <- rows(harness)
      // The old repository turns out to live on under another name: its upload finds its row.
      back      <- identity(harness)(_.record(repo("payments-legacy", 74, Visibility.Private)))
      afterBack <- rows(harness)
    } yield expect.all(
      old != fresh,
      found == List(
        Row(
          old.value,
          "acme",
          s"payments${RepoIdentity.RetiredMarker}${old.value}",
          "private",
          Some(74L)
        ),
        Row(fresh.value, "acme", "payments", "internal", Some(99L))
      ),
      back == old,
      afterBack.map(_.fullName) == List("acme/payments-legacy", "acme/payments")
    )
  }

  test("a retired row is hidden even if the repository that took its name is public") {
    for {
      harness <- IngestHarness.create("identity_reuse_public")
      old     <- identity(harness)(_.record(repo("docs", 74, Visibility.Internal)))
      _       <- identity(harness)(_.record(repo("docs", 99, Visibility.Public)))
      found   <- rows(harness)
    } yield expect(found.find(_.id == old.value).map(_.visibility) == Some("private"))
  }

  test("a rename the webhook missed, onto a name a row without an id holds, takes the name over") {
    for {
      harness <- IngestHarness.create("identity_takeover")
      known   <- identity(harness)(_.record(repo("old-name", 74)))
      // An operator registered the new name and bound an upload token to that row.
      shell <- unidentified(harness, "new-name", "private")
      token <- IO(
                 harness.database.withConnection { connection =>
                   val id = connection.insertId(
                     """INSERT INTO upload_token (name, token_lookup, token_salt, token_hash)
                        VALUES ('jenkins', ?, ?, ?) RETURNING id""",
                     Array.fill[Byte](32)(1),
                     Array.fill[Byte](16)(2),
                     Array.fill[Byte](32)(3)
                   )
                   val _ = connection.exec(
                     "INSERT INTO upload_token_repo (upload_token_id, repo_id) VALUES (?, ?)",
                     id,
                     shell.value
                   )
                   id
                 }
               )
      uploaded <- identity(harness)(_.record(repo("new-name", 74)))
      found    <- rows(harness)
      bound    <-
        IO(
          harness.database.withConnection(
            _.query("SELECT repo_id FROM upload_token_repo WHERE upload_token_id = ?", token)(
              _.getLong(1)
            ).toList
          )
        )
    } yield expect.all(
      uploaded == known,
      found.find(_.id == known.value).map(_.fullName) == Some("acme/new-name"),
      found.find(_.id == shell.value).map(_.visibility) == Some("private"),
      found.find(_.id == shell.value).exists(_.name.contains(RepoIdentity.RetiredMarker)),
      // The token was bound to the name, which is all that row was: it goes with the name.
      bound == List(known.value)
    )
  }

  test("ingest finds a renamed repository's row by its id, not by the name it was queued under") {
    for {
      harness <- IngestHarness.create("identity_resolve")
      known   <- identity(harness)(_.record(repo("old-name", 74)))
      _       <- identity(harness)(_.record(repo("new-name", 74)))
      // The job was queued while the row was still called `old-name`.
      resolved <- identity(harness)(_.resolve(repo("old-name", 74)))
      byName   <- identity(harness)(
                  _.resolve(RepoCoordinates("acme", "elsewhere", "main", Visibility.Internal))
                )
      found <- rows(harness)
    } yield expect.all(
      resolved == known,
      byName != known,
      found.map(_.fullName) == List("acme/new-name", "acme/elsewhere")
    )
  }

  test("following GHE's name renames the row when the name is free, and touches nothing else") {
    for {
      harness <- IngestHarness.create("identity_follow")
      known   <- identity(harness)(_.record(repo("old-name", 74)))
      other   <- identity(harness)(_.record(repo("taken", 99)))
      unknown <- identity(harness)(_.follow(GheRepoId(1L), "acme", "anything"))
      same    <- identity(harness)(_.follow(GheRepoId(74L), "ACME", "Old-Name"))
      taken   <- identity(harness)(_.follow(GheRepoId(74L), "acme", "taken"))
      moved   <- identity(harness)(_.follow(GheRepoId(74L), "new-owner", "new-name"))
      found   <- rows(harness)
    } yield expect.all(
      unknown.isEmpty,
      same == Some(Followed.Unchanged(KnownRepo(known, "acme", "old-name"))),
      taken == Some(Followed.NameTaken(KnownRepo(known, "acme", "old-name"))),
      moved == Some(Followed.Renamed(known, "acme/old-name", "new-owner/new-name")),
      found == List(
        Row(known.value, "new-owner", "new-name", "internal", Some(74L)),
        Row(other.value, "acme", "taken", "internal", Some(99L))
      )
    )
  }

  test("without an id a row is found by name, and keeps whatever id it has") {
    for {
      harness <- IngestHarness.create("identity_by_name")
      known   <- identity(harness)(_.record(repo("widgets", 74)))
      again   <- identity(harness)(
                 _.record(RepoCoordinates("acme", "widgets", "main", Visibility.Private))
               )
      found <- rows(harness)
    } yield expect.all(
      again == known,
      found == List(Row(known.value, "acme", "widgets", "private", Some(74L)))
    )
  }
}
