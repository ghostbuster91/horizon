package horizon.auth

import java.time.Instant
import java.util.concurrent.CancellationException

import scala.concurrent.duration.*

import cats.effect.{
  Clock,
  Deferred,
  IO,
  Outcome,
  Ref
}
import cats.syntax.all.*
import com.nimbusds.jose.jwk.JWKSet
import org.http4s.Uri
import org.http4s.client.Client

/** Where [[GheActionsOidc]] gets the keys it verifies CI's OIDC tokens against.
  * Polymorphic for the same reason as [[GheOAuth]]: one real implementation, swapped for
  * a canned [[JWKSet]] in tests.
  */
trait JwksSource[F[_]] {
  def current: F[JWKSet]

  /** Bypasses the TTL cache and fetches fresh — for the one case where staleness is
    * itself the problem: a JWT's `kid` not matching anything cached, which key rotation
    * causes for every verifier in the window between GHE rotating and this cache's TTL
    * expiring.
    */
  def forceRefresh: F[JWKSet]
}

/** Fetches GHE's JWKS over HTTP and caches it — no Caffeine here, unlike the per-user ACL
  * cache spec §5 describes: this is a single key ("the current JWKS"), not a
  * per-user map, so a bare `Ref` with a timestamp is the whole cache a TTL needs.
  */
object JwksSource {

  val DefaultForceRefreshCooldown: FiniteDuration = 30.seconds

  def instance(
      client: Client[IO],
      jwksUri: Uri,
      ttl: FiniteDuration,
      forceRefreshCooldown: FiniteDuration = DefaultForceRefreshCooldown
  ): IO[JwksSource[IO]] =
    (
      Ref.of[IO, Option[(Instant, JWKSet)]](None),
      Ref.of[IO, Option[Deferred[IO, Either[Throwable, JWKSet]]]](None)
    ).mapN { (cache, inflight) =>
      new JwksSource[IO] {
        def current: IO[JWKSet] =
          Clock[IO].realTimeInstant.flatMap { now =>
            cache.get.flatMap {
              case Some((fetchedAt, jwks)) if fetchedAt.plusMillis(ttl.toMillis).isAfter(now) =>
                IO.pure(jwks)
              case _ => singleFlightRefresh(now)
            }
          }

        // Throttled by `forceRefreshCooldown` so an attacker sending JWTs with random
        // unknown `kid` values cannot trigger an outbound HTTP fetch to GHE on every
        // request, while still picking up real key rotations within seconds.
        def forceRefresh: IO[JWKSet] =
          Clock[IO].realTimeInstant.flatMap { now =>
            cache.get.flatMap {
              case Some((fetchedAt, jwks))
                  if forceRefreshCooldown > Duration.Zero &&
                    fetchedAt.plusMillis(forceRefreshCooldown.toMillis).isAfter(now) =>
                IO.pure(jwks)
              case _ => singleFlightRefresh(now)
            }
          }

        // Every caller whose cache check misses the TTL races here at once; only the
        // one that wins the `modify` installs its own Deferred and actually fetches —
        // everyone else just awaits that winner's result. The acquire/cleanup is wrapped
        // in `IO.uncancelable` with `guaranteeCase` so if the winning fiber is canceled
        // mid-HTTP-fetch, `inflight` is cleared and `candidate` is completed instead of
        // stranding all waiters (and every future caller) forever.
        private def singleFlightRefresh(now: Instant): IO[JWKSet] =
          Deferred[IO, Either[Throwable, JWKSet]].flatMap { candidate =>
            IO.uncancelable { poll =>
              inflight
                .modify {
                  case Some(existing) => (Some(existing), existing)
                  case None           => (Some(candidate), candidate)
                }
                .flatMap { winner =>
                  if winner eq candidate then
                    poll(refresh(now)).attempt
                      .guaranteeCase {
                        case Outcome.Succeeded(io) =>
                          io.flatMap(result =>
                            inflight.set(None) *> candidate.complete(result).void
                          )
                        case Outcome.Errored(err) =>
                          inflight.set(None) *> candidate.complete(Left(err)).void
                        case Outcome.Canceled() =>
                          inflight.set(None) *>
                            candidate
                              .complete(Left(new CancellationException("JWKS refresh canceled")))
                              .void
                      }
                      .flatMap(IO.fromEither)
                  else poll(winner.get).flatMap(IO.fromEither)
                }
            }
          }

        private def refresh(now: Instant): IO[JWKSet] =
          for {
            body <- client.expect[String](jwksUri)
            // JWKSet.parse's checked ParseException surfaces as a failed IO the same way
            // any other exception thrown inside `IO.apply` does — no explicit catch
            // needed for it to become a validate()-visible failure rather than a crash.
            jwks <- IO(JWKSet.parse(body))
            _    <- cache.set(Some((now, jwks)))
          } yield jwks
      }
    }
}
