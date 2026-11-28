package horizon.auth

import cats.effect.{Clock, IO}
import weaver.SimpleIOSuite

object UploadTokensSuite extends SimpleIOSuite {

  test("a token verifies against the repo it was issued for") {
    val harness = AuthHarness.create("upload_tokens_basic")
    harness.withSession { session =>
      for {
        repoId    <- harness.repo("acme", "widgets")
        (id, raw) <- UploadTokens.sql(session).issue("ci-runner", List(repoId), None)
        result    <- UploadTokens.sql(session).verify(raw, repoId)
      } yield expect.same(Some(id), result)
    }
  }

  test("a token does not verify against a repo it was not bound to") {
    val harness = AuthHarness.create("upload_tokens_unbound_repo")
    harness.withSession { session =>
      for {
        boundRepo <- harness.repo("acme", "bound")
        otherRepo <- harness.repo("acme", "other")
        (_, raw)  <- UploadTokens.sql(session).issue("ci-runner", List(boundRepo), None)
        result    <- UploadTokens.sql(session).verify(raw, otherRepo)
      } yield expect.same(None, result)
    }
  }

  test("a token with the wrong secret does not verify") {
    val harness = AuthHarness.create("upload_tokens_wrong_secret")
    harness.withSession { session =>
      for {
        repoId <- harness.repo("acme", "secretcheck")
        _      <- UploadTokens.sql(session).issue("ci-runner", List(repoId), None)
        result <- UploadTokens
                    .sql(session)
                    .verify(RandomTokens.encode(scodec.bits.ByteVector.fill(32)(1)), repoId)
      } yield expect.same(None, result)
    }
  }

  test("an expired token does not verify") {
    val harness = AuthHarness.create("upload_tokens_expired")
    harness.withSession { session =>
      for {
        repoId   <- harness.repo("acme", "expired")
        now      <- Clock[IO].realTimeInstant
        (_, raw) <-
          UploadTokens.sql(session).issue("ci-runner", List(repoId), Some(now.minusSeconds(60)))
        result <- UploadTokens.sql(session).verify(raw, repoId)
      } yield expect.same(None, result)
    }
  }

  test("a token with no expiry verifies indefinitely") {
    val harness = AuthHarness.create("upload_tokens_no_expiry")
    harness.withSession { session =>
      for {
        repoId   <- harness.repo("acme", "noexpiry")
        (_, raw) <- UploadTokens.sql(session).issue("ci-runner", List(repoId), None)
        result   <- UploadTokens.sql(session).verify(raw, repoId)
      } yield expect(result.isDefined)
    }
  }

  test("a revoked token no longer verifies") {
    val harness = AuthHarness.create("upload_tokens_revoked")
    harness.withSession { session =>
      for {
        repoId    <- harness.repo("acme", "revokeme")
        (id, raw) <- UploadTokens.sql(session).issue("ci-runner", List(repoId), None)
        _         <- UploadTokens.sql(session).revoke(id)
        result    <- UploadTokens.sql(session).verify(raw, repoId)
      } yield expect.same(None, result)
    }
  }

  test("issuing a token bound to no repos is rejected") {
    val harness = AuthHarness.create("upload_tokens_empty_repos")
    harness
      .withSession(session => UploadTokens.sql(session).issue("ci-runner", Nil, None).attempt)
      .map(result => expect(result.isLeft))
  }
}
