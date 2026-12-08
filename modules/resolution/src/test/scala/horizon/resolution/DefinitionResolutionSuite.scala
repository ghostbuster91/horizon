package horizon.resolution

import cats.effect.IO
import weaver.SimpleIOSuite

import horizon.db.*
import horizon.scip.RepoId

/** Spec §2's algorithm, end to end against a real Postgres — these statements are
  * themselves the thing under test, same reasoning as `modules/db`'s own suite.
  *
  * One shared, migrated database for the whole suite (as `SchemaInvariantsSuite` does):
  * every test picks its own repo/org names, so nothing here depends on test order.
  *
  * The cross-repo exact join (`"exact resolution joins a consumer to a library's release
  * snapshot"` below) is spec §8's verification item 1, run as a standing test rather than
  * a one-off: a released library repo and a separate consumer repo, joined by nothing but
  * the byte-identical symbol string. The sentinel-stop test is §8 item 2's counterpart for
  * this algorithm specifically — not just "the hash can't collide", but "step 2 stops
  * before even trying", which the hash alone would not prove.
  */
object DefinitionResolutionSuite extends SimpleIOSuite {

  private val database = TestPostgres.migrated("resolution")

  private val allowAll: RepoId => IO[Boolean]  = _ => IO.pure(true)
  private val allowNone: RepoId => IO[Boolean] = _ => IO.pure(false)

  private def withRows[A](use: Rows => A): IO[A] =
    IO.blocking(database.withConnection(connection => use(Rows(connection))))

  private def resolve(
      symbolId: Long,
      fromSnapshot: Long,
      visible: RepoId => IO[Boolean] = allowAll
  ): IO[Option[ResolvedDefinition]] =
    Sessions
      .single(database.config)
      .use(session =>
        DefinitionResolution
          .sql(session)
          .resolve(SymbolId(symbolId), SnapshotId(fromSnapshot), visible)
      )

  test("step 1: a local definition wins outright") {
    for {
      found <- withRows { rows =>
                 val repo     = rows.repo("acme", "local")
                 val snapshot = rows.snapshot(repo)
                 val document = rows.document(snapshot, "Foo.java")
                 val symbol   =
                   rows.symbol(
                     "scip-java maven maven/com.example/lib 1.0.0 com/example/Foo#bar().",
                     repo
                   )
                 rows.definition(symbol, snapshot, document)
                 (symbol, snapshot, document, repo)
               }
      (symbol, snapshot, document, repo) = found
      result                            <- resolve(symbol, snapshot)
    } yield expect.all(
      result.map(_.precision).contains(ResolutionPrecision.Exact),
      result.map(_.documentId.value).contains(document),
      result.map(_.repoId.value).contains(repo)
    )
  }

  test("step 2: a sentinel symbol never joins beyond the snapshot that referenced it") {
    // Same repo, same symbol row (sentinel hashes are repo-scoped, so there is only one
    // row to share) — a release snapshot defines it, a separate branch_head snapshot of
    // the *same* repository only references it. Were step 2 not an explicit stop, step 3's
    // exact lookup would find this definition: same repo, same hash, both `ready`. It must
    // not.
    for {
      found <- withRows { rows =>
                 val repo    = rows.repo("acme", "leaf")
                 val release =
                   rows.snapshot(
                     repo,
                     commitSha = Rows.sha(31),
                     kind = "release",
                     ref = "refs/tags/v1"
                   )
                 val releaseDoc = rows.document(release, "Methods.java")
                 val symbol     = rows.symbol("scip-java maven . . leaf/Methods#", repo)
                 rows.definition(symbol, release, releaseDoc)
                 val branchHead =
                   rows.snapshot(
                     repo,
                     commitSha = Rows.sha(32),
                     kind = "branch_head",
                     ref = "refs/heads/main"
                   )
                 (symbol, branchHead)
               }
      (symbol, branchHead) = found
      result              <- resolve(symbol, branchHead)
    } yield expect(result.isEmpty)
  }

  test("step 3: exact resolution joins a consumer to a library's release snapshot") {
    // Spec §8 verification item 1: the released library's definition and the consumer's
    // reference are the same symbol row because they are the same string, version
    // included — the cross-repo join is string equality, not a heuristic.
    for {
      found <- withRows { rows =>
                 val library = rows.repo("acme", "mylib")
                 val release =
                   rows.snapshot(
                     library,
                     commitSha = Rows.sha(41),
                     kind = "release",
                     ref = "refs/tags/v1.2.3"
                   )
                 val libraryDoc = rows.document(release, "Foo.java")
                 val symbol     =
                   rows.symbol(
                     "scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#bar().",
                     library
                   )
                 rows.definition(symbol, release, libraryDoc)
                 val consumer     = rows.repo("acme", "consumer")
                 val consumerHead =
                   rows.snapshot(consumer, commitSha = Rows.sha(42), ref = "refs/heads/main")
                 (symbol, consumerHead, library, release, libraryDoc)
               }
      (symbol, consumerHead, library, release, libraryDoc) = found
      result                                              <- resolve(symbol, consumerHead)
    } yield expect.all(
      result.map(_.precision).contains(ResolutionPrecision.Exact),
      result.map(_.repoId.value).contains(library),
      result.map(_.snapshotId.value).contains(release),
      result.map(_.documentId.value).contains(libraryDoc)
    )
  }

  test("step 3: a branch_head definition is preferred over a release at the same version") {
    // Both are equally exact, but a release snapshot has no occurrences to browse onward
    // from (spec §3's "known cliff") — prefer the one that keeps the caller navigable.
    for {
      found <- withRows { rows =>
                 val library = rows.repo("acme", "preferred")
                 val release =
                   rows.snapshot(
                     library,
                     commitSha = Rows.sha(51),
                     kind = "release",
                     ref = "refs/tags/v1.0.0"
                   )
                 val releaseDoc = rows.document(release, "Foo.java")
                 val symbol     =
                   rows.symbol(
                     "scip-java maven maven/com.example/preferred 1.0.0 com/example/Foo#bar().",
                     library
                   )
                 rows.definition(symbol, release, releaseDoc)
                 val branch =
                   rows.snapshot(
                     library,
                     commitSha = Rows.sha(52),
                     kind = "branch_head",
                     ref = "refs/heads/main"
                   )
                 val branchDoc = rows.document(branch, "Foo.java")
                 rows.definition(symbol, branch, branchDoc)
                 val elsewhere =
                   rows.snapshot(rows.repo("acme", "elsewhere-3"), commitSha = Rows.sha(53))
                 (symbol, elsewhere, branch, branchDoc)
               }
      (symbol, elsewhere, branch, branchDoc) = found
      result                                <- resolve(symbol, elsewhere)
    } yield expect.all(
      result.map(_.snapshotId.value).contains(branch),
      result.map(_.documentId.value).contains(branchDoc)
    )
  }

  test("step 4: approximate fallback picks the highest version at or below the one requested") {
    for {
      found <- withRows { rows =>
                 val library                                            = rows.repo("acme", "ranked")
                 val descriptor                                         = "com/example/Foo#bar()."
                 def releaseOf(version: String, sha: Int): (Long, Long) = {
                   val snapshot = rows.snapshot(
                     library,
                     commitSha = Rows.sha(sha),
                     kind = "release",
                     ref = s"refs/tags/v$version"
                   )
                   val document = rows.document(snapshot, "Foo.java")
                   val symbol   =
                     rows.symbol(
                       s"scip-java maven maven/com.example/ranked $version $descriptor",
                       library
                     )
                   rows.definition(symbol, snapshot, document)
                   (snapshot, document)
                 }
                 val (snapshot120, _)      = releaseOf("1.2.0", 61)
                 val (snapshot130, doc130) = releaseOf("1.3.0", 62)
                 val consumer              = rows.repo("acme", "ranked-consumer")
                 val consumerHead          = rows.snapshot(consumer, commitSha = Rows.sha(63))
                 val requested140          =
                   rows.symbol(
                     s"scip-java maven maven/com.example/ranked 1.4.0 $descriptor",
                     consumer
                   )
                 (requested140, consumerHead, snapshot130, doc130, snapshot120)
               }
      (requested, consumerHead, snapshot130, doc130, snapshot120) = found
      result                                                     <- resolve(requested, consumerHead)
    } yield expect.all(
      result.map(_.precision).contains(ResolutionPrecision.Approximate),
      result.map(_.snapshotId.value).contains(snapshot130),
      result.map(_.documentId.value).contains(doc130),
      !result.map(_.snapshotId.value).contains(snapshot120)
    )
  }

  test("step 4: with nothing at or below the requested version, fall back to the newest") {
    for {
      found <- withRows { rows =>
                 val library                                    = rows.repo("acme", "ranked-old")
                 val descriptor                                 = "com/example/Foo#bar()."
                 def releaseOf(version: String, sha: Int): Long = {
                   val snapshot = rows.snapshot(
                     library,
                     commitSha = Rows.sha(sha),
                     kind = "release",
                     ref = s"refs/tags/v$version"
                   )
                   val document = rows.document(snapshot, "Foo.java")
                   val symbol   =
                     rows.symbol(
                       s"scip-java maven maven/com.example/ranked-old $version $descriptor",
                       library
                     )
                   rows.definition(symbol, snapshot, document)
                   snapshot
                 }
                 val _              = releaseOf("1.2.0", 71)
                 val newest         = releaseOf("1.3.0", 72)
                 val consumer       = rows.repo("acme", "ranked-old-consumer")
                 val consumerHead   = rows.snapshot(consumer, commitSha = Rows.sha(73))
                 val requestedOlder =
                   rows.symbol(
                     s"scip-java maven maven/com.example/ranked-old 1.0.0 $descriptor",
                     consumer
                   )
                 (requestedOlder, consumerHead, newest)
               }
      (requested, consumerHead, newest) = found
      result                           <- resolve(requested, consumerHead)
    } yield expect.all(
      result.map(_.precision).contains(ResolutionPrecision.Approximate),
      result.map(_.snapshotId.value).contains(newest)
    )
  }

  test("step 4: a Go branch head's revision does not outrank a release") {
    // scip-go versions an untagged module by its commit: here `45c23e5380f6`, which as
    // version tokens sorted above every `v` release and won "newest". A reference to
    // v1.0.9, with only v1.1.0 and the head indexed, now lands on the release.
    for {
      found <- withRows { rows =>
                 val library    = rows.repo("acme", "golib")
                 val descriptor = "`example.com/golib`/Flag#"
                 val release    = rows.snapshot(
                   library,
                   commitSha = Rows.sha(101),
                   kind = "release",
                   ref = "refs/tags/v1.1.0",
                   toolName = "scip-go"
                 )
                 val releaseDoc = rows.document(release, "flag.go")
                 rows.definition(
                   rows.symbol(s"scip-go gomod example.com/golib v1.1.0 $descriptor", library),
                   release,
                   releaseDoc
                 )
                 val head    = rows.snapshot(library, commitSha = Rows.sha(102), toolName = "scip-go")
                 val headDoc = rows.document(head, "flag.go")
                 rows.definition(
                   rows
                     .symbol(s"scip-go gomod example.com/golib 45c23e5380f6 $descriptor", library),
                   head,
                   headDoc
                 )
                 val consumer     = rows.repo("acme", "golib-consumer")
                 val consumerHead =
                   rows.snapshot(consumer, commitSha = Rows.sha(103), toolName = "scip-go")
                 val requested =
                   rows.symbol(s"scip-go gomod example.com/golib v1.0.9 $descriptor", consumer)
                 (requested, consumerHead, release)
               }
      (requested, consumerHead, release) = found
      result                            <- resolve(requested, consumerHead)
    } yield expect.all(
      result.map(_.precision).contains(ResolutionPrecision.Approximate),
      result.map(_.snapshotId.value).contains(release)
    )
  }

  test("a reference of unknown version resolves approximately, never exactly elsewhere") {
    // scip-go writes `.` for a module it cannot version. Another repository that indexed
    // the same module path without a version has the same string, which is not the same
    // code: its definition must not be an exact match. The real release is the answer,
    // as an approximate one.
    for {
      found <- withRows { rows =>
                 val descriptor = "`example.com/unversioned`/Run()."
                 val library    = rows.repo("acme", "unversioned")
                 val release    = rows.snapshot(
                   library,
                   commitSha = Rows.sha(104),
                   kind = "release",
                   ref = "refs/tags/v1.2.0",
                   toolName = "scip-go"
                 )
                 val releaseDoc = rows.document(release, "run.go")
                 rows.definition(
                   rows
                     .symbol(s"scip-go gomod example.com/unversioned v1.2.0 $descriptor", library),
                   release,
                   releaseDoc
                 )
                 val unversioned = s"scip-go gomod example.com/unversioned . $descriptor"
                 val fork        = rows.repo("other", "unversioned-fork")
                 val forkHead    = rows.snapshot(fork, commitSha = Rows.sha(105), toolName = "scip-go")
                 val forkDoc     = rows.document(forkHead, "run.go")
                 rows.definition(rows.symbol(unversioned, fork), forkHead, forkDoc)
                 val consumer     = rows.repo("acme", "unversioned-consumer")
                 val consumerHead =
                   rows.snapshot(consumer, commitSha = Rows.sha(106), toolName = "scip-go")
                 (rows.symbol(unversioned, consumer), consumerHead, release)
               }
      (requested, consumerHead, release) = found
      result                            <- resolve(requested, consumerHead)
    } yield expect.all(
      result.map(_.precision).contains(ResolutionPrecision.Approximate),
      result.map(_.snapshotId.value).contains(release)
    )
  }

  test("nothing indexed at all resolves to nothing") {
    for {
      found <- withRows { rows =>
                 val repo     = rows.repo("acme", "nothing")
                 val snapshot = rows.snapshot(repo)
                 val symbol   =
                   rows.symbol(
                     "scip-java maven maven/com.example/lonely 1.0.0 com/example/Lonely#thing().",
                     repo
                   )
                 (symbol, snapshot)
               }
      (symbol, snapshot) = found
      result            <- resolve(symbol, snapshot)
    } yield expect(result.isEmpty)
  }

  test(
    "step 5: a resolved definition in a repo the viewer cannot see is indistinguishable from unresolved"
  ) {
    for {
      found <- withRows { rows =>
                 val library = rows.repo("acme", "hidden")
                 val release =
                   rows.snapshot(
                     library,
                     commitSha = Rows.sha(81),
                     kind = "release",
                     ref = "refs/tags/v1.0.0"
                   )
                 val document = rows.document(release, "Foo.java")
                 val symbol   =
                   rows.symbol(
                     "scip-java maven maven/com.example/hidden 1.0.0 com/example/Foo#bar().",
                     library
                   )
                 rows.definition(symbol, release, document)
                 val consumer     = rows.repo("acme", "hidden-consumer")
                 val consumerHead = rows.snapshot(consumer, commitSha = Rows.sha(82))
                 (symbol, consumerHead)
               }
      (symbol, consumerHead) = found
      denied                <- resolve(symbol, consumerHead, allowNone)
      allowed               <- resolve(symbol, consumerHead, allowAll)
    } yield expect.all(denied.isEmpty, allowed.isDefined)
  }

  test("a definition in a snapshot that is not ready is invisible to resolution") {
    for {
      found <- withRows { rows =>
                 val repo     = rows.repo("acme", "not-ready")
                 val stale    = rows.snapshot(repo, commitSha = Rows.sha(91), status = "superseded")
                 val document = rows.document(stale, "Foo.java")
                 val symbol   =
                   rows.symbol(
                     "scip-java maven maven/com.example/notready 1.0.0 com/example/Foo#bar().",
                     repo
                   )
                 rows.definition(symbol, stale, document)
                 val elsewhere =
                   rows.snapshot(rows.repo("acme", "elsewhere-9"), commitSha = Rows.sha(92))
                 (symbol, elsewhere)
               }
      (symbol, elsewhere) = found
      result             <- resolve(symbol, elsewhere)
    } yield expect(result.isEmpty)
  }
}
