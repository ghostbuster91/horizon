package horizon.api

import scala.concurrent.duration.*

import cats.effect.{Clock, IO, Ref}

import horizon.auth.UserId

/** Per-user token-bucket rate limiter for ad-hoc GraphQL queries (spec §6: "persisted
  * queries for the frontend; ad-hoc queries only for authenticated humans, at a lower
  * rate limit").
  *
  * Persisted queries and CI control-plane operations deliberately bypass this limiter;
  * only authenticated human ad-hoc queries consume a token.
  */
trait AdHocRateLimiter[F[_]] {

  /** Consumes one token for `userId`, returning `true` if allowed or `false` if throttled. */
  def allow(userId: UserId): F[Boolean]
}

object AdHocRateLimiter {

  val DefaultPermitsPerMinute: Int = 60
  val DefaultBurst: Int            = 20

  private val IdleEvictionWindowNanos: Long = 10.minutes.toNanos
  private val SweepThreshold: Int           = 1024

  private final case class Bucket(tokens: Double, lastRefillNanos: Long)

  /** No-op limiter used by tests that do not exercise rate limiting. */
  val unlimited: AdHocRateLimiter[IO] = new AdHocRateLimiter[IO] {
    override def allow(userId: UserId): IO[Boolean] = IO.pure(true)
  }

  /** Constructs a thread-safe in-memory token bucket limiter.
    *
    * `permitsPerMinute` sets the steady-state refill rate and `burst` sets the maximum
    * accumulated tokens. Stale entries idle for more than 10 minutes are pruned whenever
    * the map exceeds [[SweepThreshold]] so memory stays bounded across long uptimes.
    */
  def instance(
      permitsPerMinute: Int = DefaultPermitsPerMinute,
      burst: Int = DefaultBurst
  ): IO[AdHocRateLimiter[IO]] =
    IO.defer {
      require(permitsPerMinute > 0, s"permitsPerMinute must be > 0, got $permitsPerMinute")
      require(burst > 0, s"burst must be > 0, got $burst")
      Ref
        .of[IO, Map[UserId, Bucket]](Map.empty)
        .map(state =>
          new TokenBucket(
            state,
            permitsPerMinute.toDouble / 60.seconds.toNanos.toDouble,
            burst.toDouble
          )
        )
    }

  private final class TokenBucket(
      state: Ref[IO, Map[UserId, Bucket]],
      tokensPerNano: Double,
      capacity: Double
  ) extends AdHocRateLimiter[IO] {

    override def allow(userId: UserId): IO[Boolean] =
      Clock[IO].monotonic.flatMap { now =>
        val nowNanos = now.toNanos
        state.modify { existing =>
          val pruned =
            if existing.size >= SweepThreshold then
              existing.filter { case (_, bucket) =>
                (nowNanos - bucket.lastRefillNanos) <= IdleEvictionWindowNanos
              }
            else existing

          val current = pruned.get(userId) match {
            case Some(bucket) =>
              val elapsed  = math.max(0L, nowNanos - bucket.lastRefillNanos)
              val refilled = math.min(capacity, bucket.tokens + elapsed * tokensPerNano)
              Bucket(refilled, nowNanos)
            case None =>
              Bucket(capacity, nowNanos)
          }

          if current.tokens >= 1.0 then
            (pruned.updated(userId, current.copy(tokens = current.tokens - 1.0)), true)
          else (pruned.updated(userId, current), false)
        }
      }
  }
}
