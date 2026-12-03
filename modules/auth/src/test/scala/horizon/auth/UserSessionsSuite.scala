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
      TokenCipher.instance(
        CipherKeys.fixed(scodec.bits.ByteVector.fill(DataKey.Bytes.toLong)(99))
      )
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

  // ADR 0024: what someone who can write to `session` could otherwise do with a sealed
  // token they cannot read.

  test("another user's sealed token copied into one's own session does not authenticate") {
    val harness = AuthHarness.create("sessions_copied_token")
    harness.withSession { session =>
      val users    = AppUsers.sql(session)
      val sessions = UserSessions.sql(session, harness.cipher)
      for {
        victim   <- users.upsert(5L, "victim")
        attacker <- users.upsert(6L, "attacker")
        theirs   <- sessions.create(victim, "gho_victim", Nil, 1.hour)
        mine     <- sessions.create(attacker, "gho_attacker", Nil, 1.hour)
        before   <- sessions.authenticate(mine.cookieValue)
        _        <- session.execute(copyToken)((theirs.lookupHash, mine.lookupHash))
        after    <- sessions.authenticate(mine.cookieValue)
        intact   <- sessions.authenticate(theirs.cookieValue)
      } yield expect.all(
        before.map(_.accessToken) == Some("gho_attacker"),
        after == None,
        intact.map(_.accessToken) == Some("gho_victim")
      )
    }
  }

  test("a session row pointed at another user does not authenticate as that user") {
    val harness = AuthHarness.create("sessions_repointed_user")
    harness.withSession { session =>
      val users    = AppUsers.sql(session)
      val sessions = UserSessions.sql(session, harness.cipher)
      for {
        victim   <- users.upsert(7L, "victim")
        attacker <- users.upsert(8L, "attacker")
        mine     <- sessions.create(attacker, "gho_attacker", Nil, 1.hour)
        _        <- session.execute(repoint)((victim, mine.lookupHash))
        after    <- sessions.authenticate(mine.cookieValue)
      } yield expect.same(None, after)
    }
  }

  private val copyToken: skunk.Command[(scodec.bits.ByteVector, scodec.bits.ByteVector)] = {
    import skunk.implicits.*
    sql"""UPDATE session SET encrypted_access_token =
            (SELECT encrypted_access_token FROM session WHERE token_hash = ${AuthCodecs.byteVectorBytea})
          WHERE token_hash = ${AuthCodecs.byteVectorBytea}""".command
  }

  private val repoint: skunk.Command[(UserId, scodec.bits.ByteVector)] = {
    import skunk.implicits.*
    sql"""UPDATE session SET user_id = ${AuthCodecs.userId}
          WHERE token_hash = ${AuthCodecs.byteVectorBytea}""".command
  }
}
