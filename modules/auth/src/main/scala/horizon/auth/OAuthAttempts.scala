package horizon.auth

import java.time.Instant

import scala.concurrent.duration.FiniteDuration

import cats.effect.{Clock, IO}
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.db.Codecs

/** `oauth_attempt`: the PKCE code_verifier, stashed server-side under the `state` value
  * that also rides along as the OAuth CSRF token, so the callback can find the verifier
  * again without a client-side cookie to carry it.
  */
final class OAuthAttempts private (session: Session[IO]) {

  def start(state: String, codeVerifier: String, ttl: FiniteDuration): IO[Unit] =
    Clock[IO].realTimeInstant.flatMap { now =>
      session
        .execute(OAuthAttemptsStatements.insert)(
          (state, codeVerifier, now.plusSeconds(ttl.toSeconds))
        )
        .void
    }

  /** Reads and deletes in one statement, so a `state` value can only ever be consumed
    * once — replaying a callback request must not resurrect the verifier. `None` covers
    * both "no such attempt" and "it expired", which the caller treats identically (spec
    * §5's authorization code flow has no use for telling them apart).
    */
  def consume(state: String): IO[Option[String]] =
    session.option(OAuthAttemptsStatements.consume)(state)
}

object OAuthAttempts {
  def sql(session: Session[IO]): OAuthAttempts = new OAuthAttempts(session)
}

private object OAuthAttemptsStatements {

  private val insertEncoder: Encoder[(String, String, Instant)] =
    text *: text *: Codecs.instant

  val insert: Command[(String, String, Instant)] =
    sql"""INSERT INTO oauth_attempt (state, code_verifier, expires_at)
          VALUES ($insertEncoder)""".command

  val consume: Query[String, String] =
    sql"""DELETE FROM oauth_attempt WHERE state = $text AND expires_at > now()
          RETURNING code_verifier""".query(text)
}
