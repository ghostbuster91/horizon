package horizon.auth

import scala.concurrent.duration.*

import weaver.SimpleIOSuite

object UserSessionsSuite extends SimpleIOSuite {

  test("create then authenticate recovers the GHE identity and the decrypted access token") {
    val harness = AuthHarness.create("sessions_roundtrip")
    harness.withSession { session =>
      val users    = AppUsers.sql(session)
      val sessions = UserSessions.sql(session, harness.cipher)
      for {
        userId <- users.upsert(1L, "octocat")
        token  <- sessions.create(userId, "gho_secretAccessToken", List("repo", "read:org"), 1.hour)
        result <- sessions.authenticate(token.cookieValue)
      } yield expect.all(
        result.map(_.userId) == Some(userId),
        result.map(_.gheLogin) == Some("octocat"),
        result.map(_.accessToken) == Some("gho_secretAccessToken"),
        result.map(_.scopes) == Some(List("repo", "read:org"))
      )
    }
  }

  test("a revoked session no longer authenticates") {
    val harness = AuthHarness.create("sessions_revoked")
    harness.withSession { session =>
      val users    = AppUsers.sql(session)
      val sessions = UserSessions.sql(session, harness.cipher)
      for {
        userId <- users.upsert(2L, "someone")
        token  <- sessions.create(userId, "gho_token2", Nil, 1.hour)
        _      <- sessions.revoke(token.cookieValue)
        result <- sessions.authenticate(token.cookieValue)
      } yield expect.same(None, result)
    }
  }

  test("an expired session no longer authenticates") {
    val harness = AuthHarness.create("sessions_expired")
    harness.withSession { session =>
      val users    = AppUsers.sql(session)
      val sessions = UserSessions.sql(session, harness.cipher)
      for {
        userId <- users.upsert(3L, "someone-else")
        token  <- sessions.create(userId, "gho_token3", Nil, (-1).seconds)
        result <- sessions.authenticate(token.cookieValue)
      } yield expect.same(None, result)
    }
  }

  test("revoking an unknown cookie is not an error") {
    val harness = AuthHarness.create("sessions_revoke_unknown")
    harness
      .withSession(session =>
        UserSessions.sql(session, harness.cipher).revoke("not-a-real-session")
      )
      .as(success)
  }

  test("a garbage cookie value fails to authenticate rather than throwing") {
    val harness = AuthHarness.create("sessions_garbage_cookie")
    harness
      .withSession(session =>
        UserSessions.sql(session, harness.cipher).authenticate("not base64 at all!!")
      )
      .map(result => expect.same(None, result))
  }

  test(
    "a session sealed with a different key is not readable, and authenticate reports it as absent"
  ) {
    val harness    = AuthHarness.create("sessions_wrong_key")
    val otherKeyed =
      TokenCipher.instance(scodec.bits.ByteVector.fill(TokenCipher.KeyBytes.toLong)(99))
    harness.withSession { session =>
      val users          = AppUsers.sql(session)
      val sessionsWriter = UserSessions.sql(session, otherKeyed)
      val sessionsReader = UserSessions.sql(session, harness.cipher)
      for {
        userId <- users.upsert(4L, "mismatched-key")
        token  <- sessionsWriter.create(userId, "gho_token4", Nil, 1.hour)
        result <- sessionsReader.authenticate(token.cookieValue)
      } yield expect.same(None, result)
    }
  }
}
