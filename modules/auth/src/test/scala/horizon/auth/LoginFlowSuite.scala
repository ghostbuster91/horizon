package horizon.auth

import scala.concurrent.duration.*

import cats.effect.{IO, Ref, Resource}
import weaver.SimpleIOSuite

/** End-to-end through [[LoginFlow]], against a real database and a hand-written
  * [[GheOAuth]] stub — the orchestration (consume the attempt, exchange the code, upsert
  * the user, open a session) is what's under test here, not GHE's wire format, which
  * [[GheOAuthSuite]] already covers against a stubbed HTTP client.
  */
object LoginFlowSuite extends SimpleIOSuite {

  private def stubOAuth(
      acceptCode: String = "the-code",
      viewer: GheViewer = GheViewer(55L, "octocat")
  ): GheOAuth[IO] =
    new GheOAuth[IO] {
      def authorizeUrl(state: String, challenge: String): org.http4s.Uri =
        org.http4s.Uri.unsafeFromString(s"https://ghe.example.com/authorize?state=$state")

      def exchangeCode(
          code: String,
          verifier: String
      ): IO[Either[GheOAuthError, GheTokenResponse]] =
        IO.pure {
          if code == acceptCode then Right(GheTokenResponse("ghu_stub", "bearer", "repo,read:org"))
          else Left(GheOAuthError.Rejected("bad_verification_code", None))
        }

      def fetchViewer(accessToken: String): IO[GheViewer] = IO.pure(viewer)
    }

  test("start persists the attempt and returns an authorize URL carrying the state") {
    val harness = AuthHarness.create("login_flow_start")
    harness.withSession { session =>
      val flow = LoginFlow.instance(stubOAuth(), Resource.pure(session), harness.cipher)
      flow.start.map(url =>
        expect(url.renderString.startsWith("https://ghe.example.com/authorize?state="))
      )
    }
  }

  test("completing a valid callback issues a session for the GHE viewer") {
    val harness = AuthHarness.create("login_flow_happy")
    harness.withSession { session =>
      val flow =
        LoginFlow.instance(
          stubOAuth(acceptCode = "good-code"),
          Resource.pure(session),
          harness.cipher
        )
      for {
        url       <- flow.start
        state      = url.params("state")
        result    <- flow.complete(state, "good-code")
        token      = result.toOption.get
        validated <- UserSessions.sql(session, harness.cipher).authenticate(token.cookieValue)
      } yield expect.all(
        result.isRight,
        validated.map(_.gheLogin) == Some("octocat"),
        validated.map(_.accessToken) == Some("ghu_stub"),
        validated.map(_.scopes) == Some(List("repo", "read:org"))
      )
    }
  }

  test("a browser login's session lasts a day") {
    val harness = AuthHarness.create("login_flow_lifetime")
    harness.withSession { session =>
      val flow = LoginFlow.instance(stubOAuth(), Resource.pure(session), harness.cipher)
      for {
        url    <- flow.start
        result <- flow.complete(url.params("state"), "the-code")
        now    <- IO.realTimeInstant
        authed <- UserSessions
                    .sql(session, harness.cipher)
                    .authenticate(result.toOption.get.cookieValue)
      } yield expect.all(
        UserSessions.Lifetime == 24.hours,
        authed.exists(s =>
          java.time.Duration
            .between(now.plusSeconds(UserSessions.Lifetime.toSeconds), s.expiresAt)
            .abs
            .getSeconds < 60
        )
      )
    }
  }

  test("completing with the wrong state is rejected without ever calling GHE") {
    val harness = AuthHarness.create("login_flow_unknown_state")
    harness.withSession { session =>
      val flow = LoginFlow.instance(stubOAuth(), Resource.pure(session), harness.cipher)
      for {
        _      <- flow.start
        result <- flow.complete("a-state-nobody-started", "any-code")
      } yield expect.same(Left(LoginError.UnknownOrExpiredState), result)
    }
  }

  test("a state can only complete a login once") {
    val harness = AuthHarness.create("login_flow_replay")
    harness.withSession { session =>
      val flow =
        LoginFlow.instance(
          stubOAuth(acceptCode = "good-code"),
          Resource.pure(session),
          harness.cipher
        )
      for {
        url    <- flow.start
        state   = url.params("state")
        first  <- flow.complete(state, "good-code")
        replay <- flow.complete(state, "good-code")
      } yield expect.all(first.isRight, replay == Left(LoginError.UnknownOrExpiredState))
    }
  }

  test("GHE rejecting the code surfaces as a typed login error") {
    val harness = AuthHarness.create("login_flow_rejected")
    harness.withSession { session =>
      val flow =
        LoginFlow.instance(
          stubOAuth(acceptCode = "good-code"),
          Resource.pure(session),
          harness.cipher
        )
      for {
        url    <- flow.start
        state   = url.params("state")
        result <- flow.complete(state, "a-completely-different-code")
      } yield expect.same(Left(LoginError.Rejected("bad_verification_code", None)), result)
    }
  }

  test("logging in twice with the same GHE identity reuses the one app_user row") {
    val harness = AuthHarness.create("login_flow_same_user_twice")
    harness.withSession { session =>
      val flow =
        LoginFlow.instance(
          stubOAuth(acceptCode = "good-code"),
          Resource.pure(session),
          harness.cipher
        )
      val sessions = UserSessions.sql(session, harness.cipher)
      for {
        urlA    <- flow.start
        resultA <- flow.complete(urlA.params("state"), "good-code")
        urlB    <- flow.start
        resultB <- flow.complete(urlB.params("state"), "good-code")
        authA   <- sessions.authenticate(resultA.toOption.get.cookieValue)
        authB   <- sessions.authenticate(resultB.toOption.get.cookieValue)
      } yield expect.same(authA.map(_.userId), authB.map(_.userId))
    }
  }

  test("complete releases the database session before calling GHE") {
    val harness = AuthHarness.create("login_flow_no_db_during_ghe")
    harness.withSession { session =>
      for {
        active   <- Ref.of[IO, Int](0)
        observed <- Ref.of[IO, List[Int]](Nil)
        tracked   = Resource.make(active.update(_ + 1).as(session))(_ => active.update(_ - 1))
        oauth     = new GheOAuth[IO] {
                  def authorizeUrl(state: String, challenge: String): org.http4s.Uri =
                    org.http4s.Uri.unsafeFromString(
                      s"https://ghe.example.com/authorize?state=$state"
                    )
                  def exchangeCode(
                      code: String,
                      verifier: String
                  ): IO[Either[GheOAuthError, GheTokenResponse]] =
                    active.get
                      .flatMap(n => observed.update(_ :+ n))
                      .as(Right(GheTokenResponse("ghu_stub", "bearer", "repo")))
                  def fetchViewer(accessToken: String): IO[GheViewer] =
                    active.get
                      .flatMap(n => observed.update(_ :+ n))
                      .as(GheViewer(55L, "octocat"))
                }
        flow    = LoginFlow.instance(oauth, tracked, harness.cipher)
        url    <- flow.start
        result <- flow.complete(url.params("state"), "good-code")
        during <- observed.get
      } yield expect.all(result.isRight, during == List(0, 0))
    }
  }
}
