package horizon.api

import cats.effect.{Clock, IO}

import horizon.auth.UserId

/** Per-user token-bucket rate limiter for ad-hoc GraphQL queries (spec §6: "persisted
  * queries for the frontend; ad-hoc queries only for authenticated humans, at a lower
  * rate limit").
  *
  * Persisted queries deliberately bypass this limiter; authenticated human ad-hoc queries
  * consume a token here.
  */
trait AdHocRateLimiter[F[_]] {

  /** Consumes one token for `userId`, returning `true` if allowed or `false` if throttled. */
  def allow(userId: UserId): F[Boolean]
}

object AdHocRateLimiter {

  val DefaultPermitsPerMinute: Int = 60
  val DefaultBurst: Int            = 20

  /** No-op limiter used by tests that do not exercise rate limiting. */
  val unlimited: AdHocRateLimiter[IO] = new AdHocRateLimiter[IO] {
    override def allow(userId: UserId): IO[Boolean] = IO.pure(true)
  }

  /** Constructs a thread-safe in-memory token bucket limiter; `clock` as
    * [[RateLimiter.instance]] takes it.
    */
  def instance(
      permitsPerMinute: Int = DefaultPermitsPerMinute,
      burst: Int = DefaultBurst,
      clock: Clock[IO] = Clock[IO]
  ): IO[AdHocRateLimiter[IO]] =
    RateLimiter.instance[UserId](permitsPerMinute, burst, clock).map { underlying =>
      new AdHocRateLimiter[IO] {
        override def allow(userId: UserId): IO[Boolean] = underlying.allow(userId)
      }
    }
}
