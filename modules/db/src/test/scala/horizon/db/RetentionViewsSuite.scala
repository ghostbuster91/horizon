package horizon.db

import weaver.{Expectations, SimpleIOSuite}

import Jdbc.*

/** The two rules the schema expresses as SQL: the onboarding queue of spec §7 and the
  * consumption-driven release GC of spec §3.
  *
  * Both are claims the design makes about data — "this list only ever names a repository
  * whose absence is costing someone a link", "a release is droppable exactly when nothing
  * consumes it". A view is the smallest thing that can be wrong about them, so each one
  * gets the cases that would silently return the wrong answer.
  */
object RetentionViewsSuite extends SimpleIOSuite {

  pureTest("the onboarding queue names unprovided packages, ranked by consumers") {
    val database = TestPostgres.migrated("unprovided")
    database.withConnection { connection =>
      val rows = Rows(connection)

      // Two services consume a library nobody has indexed...
      val wanted   = rows.pkg("maven/com.example/wanted", "2.0.0")
      val serviceA = rows.snapshot(rows.repo("acme", "service-a"), commitSha = Rows.sha(1))
      val serviceB = rows.snapshot(rows.repo("acme", "service-b"), commitSha = Rows.sha(2))
      rows.consumes(wanted, serviceA)
      rows.consumes(wanted, serviceB)

      // ...one consumes a library that *is* indexed, so it is not a gap...
      val provided = rows.pkg("maven/com.example/provided", "1.0.0")
      val provider =
        rows.snapshot(rows.repo("acme", "provider"), commitSha = Rows.sha(3), kind = "release")
      rows.consumes(provided, serviceA)
      rows.provides(provided, provider)

      // ...one consumes something with only a single consumer, to check the ranking...
      val niche = rows.pkg("maven/com.example/niche", "0.1.0")
      rows.consumes(niche, serviceB)

      // ...and everyone consumes the JDK, which is unprovided by construction, and so
      // is Go's standard library, under a version per `go` directive (V16).
      val jdk = rows.pkg("jdk", "21")
      rows.consumes(jdk, serviceA)
      rows.consumes(jdk, serviceB)
      rows.consumes(rows.pkg("github.com/golang/go/src", "go1.15"), serviceA)
      rows.consumes(rows.pkg("github.com/golang/go/src", "go1.22"), serviceB)

      val queue = connection.query(
        """SELECT name, version, consumer_snapshots, consumer_repos
             FROM unprovided_package ORDER BY consumer_snapshots DESC, name"""
      )(r => (r.getString(1), r.getString(2), r.getLong(3), r.getLong(4)))

      expect.same(
        Vector(
          ("maven/com.example/wanted", "2.0.0", 2L, 2L),
          ("maven/com.example/niche", "0.1.0", 1L, 1L)
        ),
        queue
      )
    }
  }

  pureTest("a package provided only by a snapshot nobody can read still counts as a gap") {
    // Reads only ever see `ready` (§4), so a provider stuck in `failed` or `pending`
    // provides nothing as far as navigation is concerned — and the onboarding queue has to
    // agree with navigation, or it will tell someone to onboard a repo they already did.
    val database = TestPostgres.migrated("unprovided_status")
    database.withConnection { connection =>
      val rows     = Rows(connection)
      val library  = rows.pkg("maven/com.example/half-ingested", "1.0.0")
      val consumer = rows.snapshot(rows.repo("acme", "consumer"), commitSha = Rows.sha(1))
      val failed   =
        rows.snapshot(rows.repo("acme", "provider"), commitSha = Rows.sha(2), status = "failed")
      rows.consumes(library, consumer)
      rows.provides(library, failed)
      val whileFailed = expect.same(1L, connection.count("SELECT count(*) FROM unprovided_package"))

      // Once a ready snapshot provides it, it leaves the queue.
      val ready = rows.snapshot(
        rows.repo("acme", "provider-2"),
        commitSha = Rows.sha(3),
        kind = "release",
        ref = "refs/tags/v1.0.0"
      )
      rows.provides(library, ready)
      whileFailed and expect.same(0L, connection.count("SELECT count(*) FROM unprovided_package"))
    }
  }

  pureTest("a consumer that is not ready does not put a package on the queue") {
    val database = TestPostgres.migrated("unprovided_consumer")
    database.withConnection { connection =>
      val rows    = Rows(connection)
      val library = rows.pkg("maven/com.example/wanted-by-nobody", "1.0.0")
      val pending = rows.snapshot(
        rows.repo("acme", "mid-ingest"),
        commitSha = Rows.sha(1),
        status = "ingesting"
      )
      rows.consumes(library, pending)
      expect.same(0L, connection.count("SELECT count(*) FROM unprovided_package"))
    }
  }

  pureTest("a release is droppable exactly when no ready snapshot consumes what it provides") {
    // §3: the rule that replaces "keep the last K releases", which would break navigation
    // for the one laggard service still pinned to an old version.
    val database = TestPostgres.migrated("droppable")
    database.withConnection { connection =>
      val rows    = Rows(connection)
      val library = rows.repo("acme", "mylib")

      val consumed =
        rows.snapshot(library, commitSha = Rows.sha(1), kind = "release", ref = "refs/tags/v1.0.0")
      val abandoned =
        rows.snapshot(library, commitSha = Rows.sha(2), kind = "release", ref = "refs/tags/v0.9.0")
      val providesNothing =
        rows.snapshot(library, commitSha = Rows.sha(3), kind = "release", ref = "refs/tags/v0.8.0")
      val head = rows.snapshot(library, commitSha = Rows.sha(4), kind = "branch_head")

      val current = rows.pkg("maven/com.example/mylib", "1.0.0")
      val old     = rows.pkg("maven/com.example/mylib", "0.9.0")
      rows.provides(current, consumed)
      rows.provides(old, abandoned)

      val laggard = rows.snapshot(rows.repo("acme", "laggard"), commitSha = Rows.sha(5))
      rows.consumes(current, laggard)

      def droppable(): Vector[String] =
        connection.query("SELECT ref FROM droppable_release_snapshot ORDER BY ref")(_.getString(1))

      val before =
        expect.same(Vector("refs/tags/v0.8.0", "refs/tags/v0.9.0"), droppable()) and
          expect(!droppable().contains("refs/heads/main")) and
          expect(head > 0 && providesNothing > 0)

      // The laggard moves on: nothing consumes 1.0.0 any more, so its release is droppable.
      val _ = connection.exec("DELETE FROM package_consumed_by WHERE snapshot_id = ?", laggard)
      before and expect.same(
        Vector("refs/tags/v0.8.0", "refs/tags/v0.9.0", "refs/tags/v1.0.0"),
        droppable()
      )
    }
  }

  pureTest("a release consumed only by an unreadable snapshot is droppable") {
    // Symmetry with the onboarding queue: if a consumer is not `ready`, no read can follow
    // the link, so keeping the provider's data buys nothing.
    val database = TestPostgres.migrated("droppable_status")
    database.withConnection { connection =>
      val rows    = Rows(connection)
      val release = rows.snapshot(
        rows.repo("acme", "lib"),
        commitSha = Rows.sha(1),
        kind = "release",
        ref = "refs/tags/v1"
      )
      val library = rows.pkg("maven/com.example/lib", "1.0.0")
      rows.provides(library, release)

      val superseded = rows.snapshot(
        rows.repo("acme", "old-consumer"),
        commitSha = Rows.sha(2),
        status = "superseded"
      )
      rows.consumes(library, superseded)
      expect.same(1L, connection.count("SELECT count(*) FROM droppable_release_snapshot"))
    }
  }

  pureTest("a release that consumes its own package does not keep itself alive") {
    // A release snapshot records what it consumes too, and a multi-module build can
    // consume a package it also provides. Without the `consumer.id <> s.id` guard every
    // such release would be immortal.
    val database = TestPostgres.migrated("droppable_self")
    database.withConnection { connection =>
      val rows    = Rows(connection)
      val release = rows.snapshot(
        rows.repo("acme", "self"),
        commitSha = Rows.sha(1),
        kind = "release",
        ref = "refs/tags/v1"
      )
      val library = rows.pkg("maven/com.example/self", "1.0.0")
      rows.provides(library, release)
      rows.consumes(library, release)
      expect.same(1L, connection.count("SELECT count(*) FROM droppable_release_snapshot"))
    }
  }

  pureTest("an in-flight release snapshot is never reported as droppable") {
    val database = TestPostgres.migrated("droppable_ingesting")
    database.withConnection { connection =>
      val rows = Rows(connection)
      val repo = rows.repo("acme", "in-flight")
      val _    = rows.snapshot(
        repo,
        commitSha = Rows.sha(1),
        kind = "release",
        ref = "refs/tags/v1.0.0",
        status = "ingesting"
      )
      val _ = rows.snapshot(
        repo,
        commitSha = Rows.sha(2),
        kind = "release",
        ref = "refs/tags/v1.0.1",
        status = "pending"
      )
      expect.same(0L, connection.count("SELECT count(*) FROM droppable_release_snapshot"))
    }
  }
}
