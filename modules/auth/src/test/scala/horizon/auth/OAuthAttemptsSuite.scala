package horizon.auth

import scala.concurrent.duration.*

import weaver.SimpleIOSuite

object OAuthAttemptsSuite extends SimpleIOSuite {

  test("consuming a known state returns its verifier") {
    val harness = AuthHarness.create("oauth_attempts_basic")
    harness.withSession { session =>
      val attempts = OAuthAttempts.sql(session)
      for {
        _      <- attempts.start("state-1", "verifier-1", 10.minutes)
        result <- attempts.consume("state-1")
      } yield expect.same(Some("verifier-1"), result)
    }
  }

  test("a state can only be consumed once") {
    val harness = AuthHarness.create("oauth_attempts_once")
    harness.withSession { session =>
      val attempts = OAuthAttempts.sql(session)
      for {
        _      <- attempts.start("state-2", "verifier-2", 10.minutes)
        first  <- attempts.consume("state-2")
        second <- attempts.consume("state-2")
      } yield expect.all(first == Some("verifier-2"), second == None)
    }
  }

  test("an expired attempt cannot be consumed") {
    val harness = AuthHarness.create("oauth_attempts_expired")
    harness.withSession { session =>
      val attempts = OAuthAttempts.sql(session)
      for {
        _      <- attempts.start("state-3", "verifier-3", (-1).seconds)
        result <- attempts.consume("state-3")
      } yield expect.same(None, result)
    }
  }

  test("consuming an unknown state returns nothing") {
    val harness = AuthHarness.create("oauth_attempts_unknown")
    harness
      .withSession(session => OAuthAttempts.sql(session).consume("never-started"))
      .map(result => expect.same(None, result))
  }
}
