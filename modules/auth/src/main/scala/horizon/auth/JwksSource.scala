package horizon.auth

import java.time.Instant

import scala.concurrent.duration.FiniteDuration

import cats.effect.{Clock, IO, Ref}
import com.nimbusds.jose.jwk.JWKSet
import org.http4s.Uri
import org.http4s.client.Client

/** Where [[GheActionsOidc]] gets the keys it verifies CI's OIDC tokens against.
  * Polymorphic for the same reason as [[GheOAuth]]: one real implementation, swapped for
  * a canned [[JWKSet]] in tests.
  */
trait JwksSource[F[_]] {
  def current: F[JWKSet]
}

/** Fetches GHE's JWKS over HTTP and caches it — no Caffeine here, unlike the per-user ACL
  * cache spec §5 describes: this is a single key ("the current JWKS"), not a
  * per-user map, so a bare `Ref` with a timestamp is the whole cache a TTL needs.
  */
object JwksSource {

  def instance(client: Client[IO], jwksUri: Uri, ttl: FiniteDuration): IO[JwksSource[IO]] =
    Ref.of[IO, Option[(Instant, JWKSet)]](None).map { cache =>
      new JwksSource[IO] {
        def current: IO[JWKSet] =
          Clock[IO].realTimeInstant.flatMap { now =>
            cache.get.flatMap {
              case Some((fetchedAt, jwks)) if fetchedAt.plusSeconds(ttl.toSeconds).isAfter(now) =>
                IO.pure(jwks)
              case _ => refresh(now)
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
