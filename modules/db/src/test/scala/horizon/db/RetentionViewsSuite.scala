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
    // A release snapshot records what it consumes too (ADR 0050), and a multi-module build
    // can consume a package it also provides. Consumption is read from heads, so no
    // release keeps itself, or another release, alive.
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

  pureTest("what a release consumes keeps nothing and puts nothing on the queue") {
    // ADR 0050 decision 5: every snapshot records `package_consumed_by`, and both views
    // count the consumers that are heads. Otherwise a release would pin its own
    // dependencies, and every library an indexed library uses would wait to be indexed.
    val database = TestPostgres.migrated("consumed_by_release")
    database.withConnection { connection =>
      val rows       = Rows(connection)
      val dependency = rows.snapshot(
        rows.repo("acme", "dependency"),
        commitSha = Rows.sha(1),
        kind = "release",
        ref = "refs/tags/v1"
      )
      val consumer = rows.snapshot(
        rows.repo("acme", "library"),
        commitSha = Rows.sha(2),
        kind = "release",
        ref = "refs/tags/v2"
      )
      val provided = rows.pkg("maven/com.example/dependency", "1.0.0")
      val missing  = rows.pkg("maven/com.example/elsewhere", "3.0.0")
      rows.provides(provided, dependency)
      rows.consumes(provided, consumer)
      rows.consumes(missing, consumer)
      expect.same(
        2L,
        connection.count("SELECT count(*) FROM droppable_release_snapshot")
      ) and expect.same(0L, connection.count("SELECT count(*) FROM unprovided_package"))
    }
  }

  pureTest("a release is kept for a package only when the exact step would read it") {
    // ADR 0050 decision 6. Three releases of a repository of many packages all provide a
    // package that did not change, and one consumer uses it. Resolution takes the release
    // indexed last, so only that one is kept for it; and once the default branch's head
    // provides it too, none is.
    val database = TestPostgres.migrated("droppable_shadowed")
    database.withConnection { connection =>
      val rows     = Rows(connection)
      val registry = rows.repo("acme", "registry")
      val stable   = rows.pkg("maven/com.example/stable", "1.0.0")
      val tags     = List("refs/tags/r1", "refs/tags/r2", "refs/tags/r3")
      tags.zipWithIndex.foreach { (tag, index) =>
        val release =
          rows.snapshot(registry, commitSha = Rows.sha(10 + index), kind = "release", ref = tag)
        rows.provides(stable, release)
      }
      rows.consumes(stable, rows.snapshot(rows.repo("acme", "consumer"), commitSha = Rows.sha(1)))

      def droppable(): Vector[String] =
        connection.query("SELECT ref FROM droppable_release_snapshot ORDER BY ref")(_.getString(1))

      val newestKept = expect.same(Vector("refs/tags/r1", "refs/tags/r2"), droppable())

      // A head that carries a release is one resolution reads as a release too.
      val marked = rows.snapshot(
        registry,
        commitSha = Rows.sha(20),
        ref = "refs/heads/feature",
        releaseRef = "refs/tags/r4"
      )
      rows.provides(stable, marked)
      val markedShadows = expect.same(tags.toVector, droppable())

      val _ = connection.exec("DELETE FROM snapshot WHERE id = ?", marked)
      rows.provides(stable, rows.snapshot(registry, commitSha = Rows.sha(21)))
      newestKept and markedShadows and expect.same(tags.toVector, droppable())
    }
  }

  pureTest("a consumer of a bundle keeps the release whose package the bundle carries") {
    // ADR 0051 decision 9. A registry's consumer names the bundle it generated from; the
    // registry's release provides the namespace. They meet through the copy the registry
    // stated, at the versions it stated.
    val database = TestPostgres.migrated("droppable_copy")
    database.withConnection { connection =>
      val rows      = Rows(connection)
      val registry  = rows.repo("acme", "registry")
      val namespace = rows.pkg("maven/com.example/greeter", "1.2.0")
      val older     = rows.pkg("maven/com.example/greeter", "1.1.0")
      val bundle    = rows.pkg("maven/com.example/bundle", "7.0.0")
      val current   =
        rows.snapshot(registry, commitSha = Rows.sha(1), kind = "release", ref = "refs/tags/r2")
      val previous =
        rows.snapshot(registry, commitSha = Rows.sha(2), kind = "release", ref = "refs/tags/r1")
      rows.provides(namespace, current)
      rows.provides(older, previous)
      rows.consumes(bundle, rows.snapshot(rows.repo("acme", "service"), commitSha = Rows.sha(3)))

      def droppable(): Vector[String] =
        connection.query("SELECT ref FROM droppable_release_snapshot ORDER BY ref")(_.getString(1))

      val unjoined = expect.same(Vector("refs/tags/r1", "refs/tags/r2"), droppable())
      rows.copy(
        registry,
        "maven/com.example/bundle"  -> "7.0.0",
        "maven/com.example/greeter" -> "1.2.0"
      )
      unjoined and expect.same(Vector("refs/tags/r1"), droppable())
    }
  }

  pureTest("a consumer of one build keeps the release of another build at that version") {
    // ADR 0051 decision 9: the same version of each package aliased to the one consumed.
    val database = TestPostgres.migrated("droppable_alias")
    database.withConnection { connection =>
      val rows    = Rows(connection)
      val library = rows.repo("acme", "library")
      val scala3  = rows.pkg("maven/com.example/foo_3", "2.0.0")
      val older   = rows.pkg("maven/com.example/foo_3", "1.0.0")
      val scala2  = rows.pkg("maven/com.example/foo_2.13", "2.0.0")
      val release =
        rows.snapshot(library, commitSha = Rows.sha(1), kind = "release", ref = "refs/tags/v2")
      val previous =
        rows.snapshot(library, commitSha = Rows.sha(2), kind = "release", ref = "refs/tags/v1")
      rows.provides(scala3, release)
      rows.provides(older, previous)
      rows.consumes(scala2, rows.snapshot(rows.repo("acme", "service"), commitSha = Rows.sha(3)))

      def droppable(): Vector[String] =
        connection.query("SELECT ref FROM droppable_release_snapshot ORDER BY ref")(_.getString(1))

      val unjoined = expect.same(Vector("refs/tags/v1", "refs/tags/v2"), droppable())
      rows.alias(release, "maven/com.example/foo_3", "maven/com.example/foo_2.13")
      unjoined and expect.same(Vector("refs/tags/v1"), droppable())
    }
  }

  pureTest("an alias counts while a snapshot resolution reads holds it and provides a name") {
    // ADR 0051 decision 3. A pull request's snapshot is not one resolution reads, and a
    // snapshot that provides neither name states nothing about them.
    val database = TestPostgres.migrated("alias_in_force")
    database.withConnection { connection =>
      val rows    = Rows(connection)
      val library = rows.repo("acme", "library")
      val jvm     = rows.pkg("maven/com.example/foo_3", "1.0.0")

      def aliases(): Vector[(String, String)] =
        connection.query("SELECT DISTINCT name, alias FROM package_alias ORDER BY name, alias")(r =>
          (r.getString(1), r.getString(2))
        )

      val pullRequest =
        rows.snapshot(library, commitSha = Rows.sha(1), ref = "refs/pull/7/merge")
      rows.provides(jvm, pullRequest)
      rows.alias(pullRequest, "maven/com.example/foo_3", "maven/com.example/foo_sjs1_3")
      val notRead = expect.same(Vector.empty, aliases())

      val stranger = rows.snapshot(rows.repo("acme", "stranger"), commitSha = Rows.sha(2))
      rows.alias(stranger, "maven/com.example/foo_3", "maven/com.example/foo_native0.5_3")
      val notProvided = expect.same(Vector.empty, aliases())

      val head = rows.snapshot(library, commitSha = Rows.sha(3))
      rows.provides(jvm, head)
      rows.alias(head, "maven/com.example/foo_3", "maven/com.example/foo_2.13")
      notRead and notProvided and expect.same(
        Vector(
          "maven/com.example/foo_2.13" -> "maven/com.example/foo_3",
          "maven/com.example/foo_3"    -> "maven/com.example/foo_2.13"
        ),
        aliases()
      )
    }
  }

  pureTest("a symbol's twins are found by its package's name, through the indexes") {
    // V25. What the views contain is tested above; this is how they are read, which is
    // what makes them usable: asked for one symbol's twins, Postgres has to take the
    // package's name down to the index of each of the four places a pair is stored. When
    // it cannot, it reads every alias in force for every symbol asked about, and the
    // implementations walk, which asks for each key it reaches, does not come back.
    //
    // The plan is the only place that shows. An index condition on the name alone also
    // says the pairs are found before the snapshots that hold them are looked at.
    val database = TestPostgres.migrated("twins_by_name")
    database.withConnection { connection =>
      val plan = connection
        .query("EXPLAIN SELECT twin_key FROM symbol_twin WHERE key = '\\x00'::bytea")(
          _.getString(1)
        )
      def conditions(column: String): Int =
        plan.count(_.trim == s"Index Cond: ($column = sym.pkg_name)")
      // Twice each: `snapshot_package_alias` and `package_copy`.
      expect.same(2, conditions("name_a")) and expect.same(2, conditions("name_b"))
    }
  }

  pureTest("a package some repository states a copy for is not on the onboarding queue") {
    // ADR 0051 decision 9: a bundle's code is the registry's, and is never indexed from
    // its jar. A package that only has an alias stays: indexing that build is how it gets
    // exact answers.
    val database = TestPostgres.migrated("unprovided_copy")
    database.withConnection { connection =>
      val rows     = Rows(connection)
      val registry = rows.repo("acme", "registry")
      val head     = rows.snapshot(registry, commitSha = Rows.sha(1))
      rows.provides(rows.pkg("maven/com.example/greeter", "1.2.0"), head)
      rows.provides(rows.pkg("maven/com.example/foo_3", "1.0.0"), head)
      rows.alias(head, "maven/com.example/foo_3", "maven/com.example/foo_2.13")
      rows.copy(
        registry,
        "maven/com.example/bundle"  -> "7.0.0",
        "maven/com.example/greeter" -> "1.2.0"
      )
      val service = rows.snapshot(rows.repo("acme", "service"), commitSha = Rows.sha(2))
      rows.consumes(rows.pkg("maven/com.example/bundle", "7.0.0"), service)
      rows.consumes(rows.pkg("maven/com.example/foo_2.13", "1.0.0"), service)
      expect.same(
        Vector("maven/com.example/foo_2.13"),
        connection.query("SELECT name FROM unprovided_package ORDER BY name")(_.getString(1))
      )
    }
  }
}
