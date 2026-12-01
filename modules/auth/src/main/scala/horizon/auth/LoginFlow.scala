package horizon.auth

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import org.http4s.Uri
import skunk.Session

/** Spec §5's human login, end to end: build the redirect, and turn the callback's
  * `(state, code)` into a server-side session. The one thing an eventual HTTP layer
  * calls into for login — everything above it (cookies, routing) is that layer's
  * problem, not this module's.
  */
final class LoginFlow private (
    oauth: GheOAuth[IO],
    sessions: Resource[IO, Session[IO]],
    cipher: TokenCipher,
    attemptTtl: FiniteDuration,
    sessionTtl: FiniteDuration
) {

  /** The URL to redirect the browser to. `state` is 256 bits of CSPRNG output stored
    * single-use via [[OAuthAttempts.consume]]; the HTTP layer must also bind `state` to
    * the initiating browser via an `HttpOnly` cookie and check it on callback to defend
    * against login CSRF (RFC 6749 §10.12).
    */
  def start: IO[Uri] =
    for {
      state    <- RandomTokens.bytes(32).map(RandomTokens.encode)
      verifier <- Pkce.generateVerifier
      _        <- sessions.use(OAuthAttempts.sql(_).start(state, verifier, attemptTtl))
    } yield oauth.authorizeUrl(state, Pkce.challengeFor(verifier))

  def complete(state: String, code: String): IO[Either[LoginError, SessionToken]] =
    sessions.use(OAuthAttempts.sql(_).consume(state)).flatMap {
      case None           => IO.pure(Left(LoginError.UnknownOrExpiredState))
      case Some(verifier) => exchange(code, verifier)
    }

  private def exchange(code: String, verifier: String): IO[Either[LoginError, SessionToken]] =
    oauth.exchangeCode(code, verifier).flatMap {
      case Left(GheOAuthError.Rejected(error, description)) =>
        IO.pure(Left(LoginError.Rejected(error, description)))
      case Left(GheOAuthError.MalformedResponse(detail)) =>
        IO.pure(Left(LoginError.ProviderError(detail)))
      case Right(token) => issueSession(token).map(Right(_))
    }

  private def issueSession(token: GheTokenResponse): IO[SessionToken] =
    for {
      viewer <- oauth.fetchViewer(token.accessToken)
      // GHE's token response spells `scope` as a comma-separated list, unlike the
      // space-separated list the authorize request sends — a quirk of its API, not a
      // choice made here.
      scopes = token.scope.split(',').filter(_.nonEmpty).toList
      // Acquire a DB session only after all outbound GHE calls have completed.
      session <- sessions.use { db =>
                   for {
                     userId  <- AppUsers.sql(db).upsert(viewer.id, viewer.login)
                     created <- UserSessions
                                  .sql(db, cipher)
                                  .create(userId, token.accessToken, scopes, sessionTtl)
                   } yield created
                 }
    } yield session
}

object LoginFlow {

  /** Defaults: an attempt window generous enough for a slow OAuth redirect round trip but
    * short enough that an abandoned login doesn't linger, and a session lifetime inside
    * which re-checking GHE permissions (spec §5's ~5 minute ACL cache) happens many times
    * over.
    */
  def instance(
      oauth: GheOAuth[IO],
      sessions: Resource[IO, Session[IO]],
      cipher: TokenCipher,
      attemptTtl: FiniteDuration = 10.minutes,
      sessionTtl: FiniteDuration = 7.days
  ): LoginFlow =
    new LoginFlow(
      oauth,
      sessions,
      cipher,
      attemptTtl,
      sessionTtl
    )
}

/** Why `complete` could not produce a session — a closed set, so a future HTTP layer can
  * turn each case into a specific user-facing answer rather than a bare failure.
  */
enum LoginError {
  case UnknownOrExpiredState
  case Rejected(error: String, description: Option[String])
  case ProviderError(detail: String)
}
