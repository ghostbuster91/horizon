package horizon.api

import scala.concurrent.duration.*

import cats.effect.{Clock, IO, Ref}

/** Thread-safe in-memory keyed token-bucket rate limiter.
  *
  * Stale buckets idle for more than 10 minutes are pruned whenever the map reaches
  * [[RateLimiter.SweepThreshold]] so memory stays bounded across long uptimes.
  */
trait RateLimiter[F[_], -K] {

  /** Consumes one token for `key`, returning `true` if allowed or `false` if throttled. */
  def allow(key: K): F[Boolean]
}

object RateLimiter {

  private val IdleEvictionWindowNanos: Long = 10.minutes.toNanos
  private val SweepThreshold: Int           = 1024

  private final case class Bucket(tokens: Double, lastRefillNanos: Long)

  /** No-op limiter used by tests that do not exercise rate limiting. */
  def unlimited[K]: RateLimiter[IO, K] = new RateLimiter[IO, K] {
    override def allow(key: K): IO[Boolean] = IO.pure(true)
  }

  /** `clock` is what the buckets refill by: the runtime's own, except in a test that has to
    * hold time still while it runs through code `TestControl` cannot drive (the ZIO side
    * of the API).
    */
  def instance[K](
      permitsPerMinute: Int,
      burst: Int,
      clock: Clock[IO] = Clock[IO]
  ): IO[RateLimiter[IO, K]] =
    IO.defer {
      require(permitsPerMinute > 0, s"permitsPerMinute must be > 0, got $permitsPerMinute")
      require(burst > 0, s"burst must be > 0, got $burst")
      Ref
        .of[IO, Map[K, Bucket]](Map.empty)
        .map(state =>
          new TokenBucket(
            state,
            clock,
            permitsPerMinute.toDouble / 60.seconds.toNanos.toDouble,
            burst.toDouble
          )
        )
    }

  private final class TokenBucket[K](
      state: Ref[IO, Map[K, Bucket]],
      clock: Clock[IO],
      tokensPerNano: Double,
      capacity: Double
  ) extends RateLimiter[IO, K] {

    override def allow(key: K): IO[Boolean] =
      clock.monotonic.flatMap { now =>
        val nowNanos = now.toNanos
        state.modify { existing =>
          val pruned =
            if existing.size >= SweepThreshold then
              existing.filter { case (_, bucket) =>
                (nowNanos - bucket.lastRefillNanos) <= IdleEvictionWindowNanos
              }
            else existing

          val current = pruned.get(key) match {
            case Some(bucket) =>
              val elapsed  = math.max(0L, nowNanos - bucket.lastRefillNanos)
              val refilled = math.min(capacity, bucket.tokens + elapsed * tokensPerNano)
              Bucket(refilled, nowNanos)
            case None =>
              Bucket(capacity, nowNanos)
          }

          if current.tokens >= 1.0 then
            (pruned.updated(key, current.copy(tokens = current.tokens - 1.0)), true)
          else (pruned.updated(key, current), false)
        }
      }
  }
}
