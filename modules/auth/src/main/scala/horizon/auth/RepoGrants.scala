package horizon.auth

import scala.concurrent.duration.*

import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*

/** [[GheRepositories]] behind a per-user cache: spec §5's "resolve the viewer's
  * accessible-repo set once ..., cached ~5 minutes per user, then filter locally".
  *
  * Fails closed. A GHE call that fails or times out reads as "no private repositories"
  * (spec §5: "a GHE outage makes Horizon show less, never more"), and that answer is kept
  * for `failureTtl` only, so an outage does not send every request back to GHE while one
  * recovered GHE is not ignored for a whole `ttl`.
  *
  * Concurrent requests for the same user share one GHE call. A grant taken away on GHE
  * stays visible here for up to `ttl`; that is the cost of not asking GHE on every request.
  */
trait RepoGrants[F[_]] {

  /** Lowercase `owner/name` of the private repositories `user` may read. */
  def readablePrivate(user: UserId, accessToken: String): F[Set[String]]
}

object RepoGrants {

  val DefaultTtl: FiniteDuration        = 5.minutes
  val DefaultFailureTtl: FiniteDuration = 30.seconds
  val DefaultTimeout: FiniteDuration    = 10.seconds

  /** `onFailure` is told about every failed GHE call; the answer is empty regardless. */
  def instance(
      source: GheRepositories[IO],
      onFailure: (UserId, Throwable) => IO[Unit],
      ttl: FiniteDuration = DefaultTtl,
      failureTtl: FiniteDuration = DefaultFailureTtl,
      timeout: FiniteDuration = DefaultTimeout
  ): IO[RepoGrants[IO]] =
    Ref.of[IO, Map[UserId, Entry]](Map.empty).map { cache =>
      new RepoGrants[IO] {

        def readablePrivate(user: UserId, accessToken: String): IO[Set[String]] =
          (IO.monotonic, Deferred[IO, Set[String]]).flatMapN { (now, fresh) =>
            cache.modify { entries =>
              entries.get(user) match {
                case Some(entry) if entry.expiresAt > now => (entries, entry.result.get)
                case _                                    =>
                  val live = entries.filter((_, entry) => entry.expiresAt > now)
                  (live.updated(user, Entry(now + ttl, fresh)), load(user, accessToken, fresh))
              }
            }.flatten
          }

        /** Uncancelable so the [[Deferred]] every waiter shares is always completed: a
          * cancelled first caller must not leave the others waiting forever.
          */
        private def load(
            user: UserId,
            accessToken: String,
            fresh: Deferred[IO, Set[String]]
        ): IO[Set[String]] =
          source
            .readablePrivate(accessToken)
            .timeout(timeout)
            .handleErrorWith(failure =>
              IO.monotonic.flatMap(now => shorten(user, fresh, now + failureTtl)) *>
                onFailure(user, failure).attempt.as(Set.empty[String])
            )
            .flatTap(fresh.complete)
            .uncancelable

        private def shorten(
            user: UserId,
            fresh: Deferred[IO, Set[String]],
            expiresAt: FiniteDuration
        ): IO[Unit] =
          cache.update(entries =>
            entries.get(user) match {
              case Some(entry) if entry.result eq fresh =>
                entries.updated(user, entry.copy(expiresAt = expiresAt))
              case _ => entries
            }
          )
      }
    }

  private final case class Entry(expiresAt: FiniteDuration, result: Deferred[IO, Set[String]])
}
