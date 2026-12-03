package horizon.auth

import scala.concurrent.duration.*

import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import weaver.SimpleIOSuite

/** The cache in front of GHE: one call per user per `ttl`, shared by concurrent requests,
  * and a failure that denies rather than passes.
  */
object RepoGrantsSuite extends SimpleIOSuite {

  private val alice = UserId(1L)
  private val bob   = UserId(2L)

  private val secret: GheGrants = GheGrants.of(List(horizon.db.GheRepoId(1L) -> "org/secret"))

  /** Answers `token -> repositories`, counting calls; an unknown token fails. */
  private def counting(
      answers: Map[String, GheGrants],
      calls: Ref[IO, Int]
  ): GheRepositories[IO] =
    new GheRepositories[IO] {
      def readablePrivate(accessToken: String): IO[GheGrants] =
        calls.update(_ + 1) *>
          IO.fromOption(answers.get(accessToken))(IllegalStateException("GHE is down"))
    }

  private val ignoreFailures: (UserId, Throwable) => IO[Unit] = (_, _) => IO.unit

  test("a user's grants are fetched once and served from the cache until they expire") {
    for {
      calls  <- Ref.of[IO, Int](0)
      grants <- RepoGrants.instance(
                  counting(Map("a" -> secret, "b" -> GheGrants.none), calls),
                  ignoreFailures,
                  ttl = 1.hour
                )
      first  <- grants.readablePrivate(alice, "a")
      second <- grants.readablePrivate(alice, "a")
      other  <- grants.readablePrivate(bob, "b")
      count  <- calls.get
    } yield expect.all(
      first == secret,
      second == first,
      other == GheGrants.none,
      count == 2
    )
  }

  test("an expired entry is fetched again") {
    for {
      calls  <- Ref.of[IO, Int](0)
      grants <- RepoGrants.instance(
                  counting(Map("a" -> secret), calls),
                  ignoreFailures,
                  ttl = Duration.Zero
                )
      _     <- grants.readablePrivate(alice, "a")
      _     <- grants.readablePrivate(alice, "a")
      count <- calls.get
    } yield expect(count == 2)
  }

  test("concurrent requests for one user share one GHE call") {
    for {
      calls   <- Ref.of[IO, Int](0)
      release <- Deferred[IO, Unit]
      slow     = new GheRepositories[IO] {
               def readablePrivate(accessToken: String): IO[GheGrants] =
                 calls.update(_ + 1) *> release.get.as(secret)
             }
      grants  <- RepoGrants.instance(slow, ignoreFailures)
      fibers  <- grants.readablePrivate(alice, "a").start.replicateA(10)
      _       <- IO.sleep(50.millis) *> release.complete(())
      results <- fibers.traverse(_.joinWithNever)
      count   <- calls.get
    } yield expect.all(count == 1, results.forall(_ == secret))
  }

  test("a failed call denies, is reported, and is retried after failureTtl, not ttl") {
    for {
      calls    <- Ref.of[IO, Int](0)
      reported <- Ref.of[IO, List[UserId]](Nil)
      grants   <- RepoGrants.instance(
                  counting(Map.empty, calls),
                  (user, _) => reported.update(_ :+ user),
                  ttl = 1.hour,
                  failureTtl = Duration.Zero
                )
      first   <- grants.readablePrivate(alice, "a")
      second  <- grants.readablePrivate(alice, "a")
      count   <- calls.get
      reports <- reported.get
    } yield expect.all(
      first == GheGrants.none,
      second == GheGrants.none,
      count == 2,
      reports == List(alice, alice)
    )
  }

  test("a GHE call slower than the timeout denies") {
    val hanging = new GheRepositories[IO] {
      def readablePrivate(accessToken: String): IO[GheGrants] = IO.never
    }
    RepoGrants
      .instance(hanging, ignoreFailures, timeout = 20.millis)
      .flatMap(_.readablePrivate(alice, "a"))
      .map(result => expect(result == GheGrants.none))
  }
}
