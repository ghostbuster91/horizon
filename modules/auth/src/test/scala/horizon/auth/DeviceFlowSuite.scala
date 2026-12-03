package horizon.auth

import scala.concurrent.duration.*

import cats.effect.{IO, Ref, Resource}
import io.circe.Json
import io.circe.syntax.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.{HttpApp, Response, Status, Uri, UrlForm}
import weaver.SimpleIOSuite

/** ADR 0010's device login: the wire format against a stubbed GHE (as [[GheOAuthSuite]]
  * does for the browser flow), and the orchestration — sealed handle, poll outcomes, the
  * session it ends in — against a real database (as [[LoginFlowSuite]] does).
  */
object DeviceFlowSuite extends SimpleIOSuite {

  private val config = GheOAuthConfig(
    host = Uri.unsafeFromString("https://ghe.example.com"),
    apiBase = Uri.unsafeFromString("https://ghe.example.com/api/v3"),
    clientId = "client-123",
    clientSecret = "secret-xyz",
    redirectUri = Uri.unsafeFromString("https://horizon.example.com/callback"),
    scopes = List("read:user", "repo")
  )

  test("the device code request posts the client id and scopes, never the secret") {
    val app = HttpApp[IO] { req =>
      req.as[UrlForm].map { form =>
        val ok = req.uri.renderString == "https://ghe.example.com/login/device/code" &&
          form.getFirst("client_id").contains("client-123") &&
          form.getFirst("scope").contains("read:user repo") &&
          form.getFirst("client_secret").isEmpty
        if ok then
          Response[IO](Status.Ok).withEntity(
            Json.obj(
              "device_code"      -> "dev-1".asJson,
              "user_code"        -> "ABCD-1234".asJson,
              "verification_uri" -> "https://ghe.example.com/login/device".asJson,
              "expires_in"       -> 900.asJson,
              "interval"         -> 5.asJson
            )
          )
        else Response[IO](Status.BadRequest)
      }
    }
    GheDeviceAuth.instance(Client.fromHttpApp(app), config).requestDeviceCode.map { result =>
      expect.same(
        Right(
          GheDeviceCode(
            "dev-1",
            "ABCD-1234",
            "https://ghe.example.com/login/device",
            900.seconds,
            5.seconds
          )
        ),
        result
      )
    }
  }

  test("a device code request GHE refuses with a 400 decodes as a rejection") {
    // What github.com answers when the OAuth app does not have device flow enabled.
    val app = HttpApp[IO](_ =>
      IO.pure(
        Response[IO](Status.BadRequest).withEntity(
          Json.obj("error" -> "device_flow_disabled".asJson)
        )
      )
    )
    GheDeviceAuth.instance(Client.fromHttpApp(app), config).requestDeviceCode.map { result =>
      expect.same(Left(GheOAuthError.Rejected("device_flow_disabled", None)), result)
    }
  }

  pureTest("every poll answer GHE gives decodes to its own outcome") {
    def err(e: String, extra: (String, Json)*) = Json.obj(("error" -> e.asJson) +: extra*)
    expect.all(
      GheDeviceAuth.decodePoll(err("authorization_pending")) == GheDevicePoll.Pending,
      GheDeviceAuth.decodePoll(err("slow_down", "interval" -> 10.asJson)) == GheDevicePoll.SlowDown(
        10.seconds
      ),
      GheDeviceAuth.decodePoll(err("expired_token")) == GheDevicePoll.Expired,
      GheDeviceAuth.decodePoll(err("access_denied")) == GheDevicePoll.Denied,
      GheDeviceAuth.decodePoll(err("incorrect_device_code")) ==
        GheDevicePoll.Failed("incorrect_device_code", None),
      GheDeviceAuth.decodePoll(
        Json.obj(
          "access_token" -> "ghu_x".asJson,
          "token_type"   -> "bearer".asJson,
          "scope"        -> "repo".asJson
        )
      ) == GheDevicePoll.Granted(GheTokenResponse("ghu_x", "bearer", "repo"))
    )
  }

  // ---- orchestration ----

  private val code =
    GheDeviceCode("the-device-code", "WXYZ-0000", "https://ghe/device", 900.seconds, 5.seconds)

  /** Answers each poll with the next scripted outcome, and records which device codes it saw. */
  private def stubDevice(
      outcomes: List[GheDevicePoll],
      seen: Ref[IO, List[String]]
  ): IO[GheDeviceAuth[IO]] =
    Ref.of[IO, List[GheDevicePoll]](outcomes).map { script =>
      new GheDeviceAuth[IO] {
        def requestDeviceCode: IO[Either[GheOAuthError, GheDeviceCode]] = IO.pure(Right(code))
        def poll(deviceCode: String): IO[GheDevicePoll]                 =
          seen.update(deviceCode :: _) *>
            script.modify {
              case next :: rest => (rest, next)
              case Nil          => (Nil, GheDevicePoll.Expired)
            }
      }
    }

  private val oauth: GheOAuth[IO] = new GheOAuth[IO] {
    def authorizeUrl(state: String, challenge: String): Uri                                       = Uri.unsafeFromString("https://unused")
    def exchangeCode(code: String, verifier: String): IO[Either[GheOAuthError, GheTokenResponse]] =
      IO.raiseError(new UnsupportedOperationException("the device flow never exchanges a code"))
    def fetchViewer(accessToken: String): IO[GheViewer] = IO.pure(GheViewer(77L, "devuser"))
  }

  test("pending, then granted: the grant is an ordinary session, usable as an hzs_ bearer") {
    val harness = AuthHarness.create("device_flow_granted")
    harness.withSession { session =>
      for {
        seen   <- Ref.of[IO, List[String]](Nil)
        device <- stubDevice(
                    List(
                      GheDevicePoll.Pending,
                      GheDevicePoll.Granted(GheTokenResponse("ghu_dev", "bearer", "read:user,repo"))
                    ),
                    seen
                  )
        flow    = DeviceFlow.instance(device, oauth, Resource.pure(session), harness.cipher)
        start  <- flow.start.map(_.toOption.get)
        first  <- flow.poll(start.handle)
        second <- flow.poll(start.handle)
        polled <- seen.get
        token   = second match {
                  case DevicePollResult.Granted(token, _) => Some(token)
                  case _                                  => None
                }
        cookie  = token.flatMap(t => SessionToken.sessionFromBearer(t.bearerValue))
        authed <- cookie.fold(IO.pure(Option.empty[AuthenticatedSession]))(
                    UserSessions.sql(session, harness.cipher).authenticate
                  )
      } yield expect.all(
        start.userCode == "WXYZ-0000",
        // The client never sees GHE's device code, only the sealed handle.
        !start.handle.contains("the-device-code"),
        first == DevicePollResult.Pending,
        second.isInstanceOf[DevicePollResult.Granted],
        polled == List("the-device-code", "the-device-code"),
        token.exists(_.bearerValue.startsWith("hzs_")),
        authed.map(_.gheLogin) == Some("devuser"),
        authed.map(_.accessToken) == Some("ghu_dev"),
        authed.map(_.scopes) == Some(List("read:user", "repo"))
      )
    }
  }

  test("a device login's session lasts a day, the same as a browser's") {
    val harness = AuthHarness.create("device_flow_lifetime")
    harness.withSession { session =>
      for {
        seen   <- Ref.of[IO, List[String]](Nil)
        device <- stubDevice(
                    List(GheDevicePoll.Granted(GheTokenResponse("ghu_dev", "bearer", "repo"))),
                    seen
                  )
        flow    = DeviceFlow.instance(device, oauth, Resource.pure(session), harness.cipher)
        start  <- flow.start.map(_.toOption.get)
        polled <- flow.poll(start.handle)
        now    <- IO.realTimeInstant
        cookie  = polled match {
                   case DevicePollResult.Granted(token, _) =>
                     SessionToken.sessionFromBearer(token.bearerValue)
                   case _ => None
                 }
        authed <- cookie.fold(IO.pure(Option.empty[AuthenticatedSession]))(
                    UserSessions.sql(session, harness.cipher).authenticate
                  )
      } yield expect(
        authed.exists(s =>
          java.time.Duration
            .between(now.plusSeconds(UserSessions.Lifetime.toSeconds), s.expiresAt)
            .abs
            .getSeconds < 60
        )
      )
    }
  }

  test("a forged or foreign handle is refused without asking GHE") {
    val harness = AuthHarness.create("device_flow_forged")
    harness.withSession { session =>
      for {
        seen   <- Ref.of[IO, List[String]](Nil)
        device <- stubDevice(List(GheDevicePoll.Pending), seen)
        flow    = DeviceFlow.instance(device, oauth, Resource.pure(session), harness.cipher)
        // A box sealed with the right key but not as a device handle: say, a session's
        // sealed GHE token lifted from the database. Its plaintext even has a handle's
        // shape, so only the context it was sealed for refuses it.
        foreign <- harness.cipher
                     .encrypt(
                       scodec.bits.ByteVector.view("1999999999\nghu_secret".getBytes("UTF-8")),
                       SealContext.session(scodec.bits.ByteVector.fill(32)(1), UserId(1L))
                     )
                     .map(RandomTokens.encode)
        garbage <- flow.poll("not-a-handle")
        refused <- flow.poll(foreign)
        polled  <- seen.get
      } yield expect.all(
        garbage.isInstanceOf[DevicePollResult.Failed],
        refused.isInstanceOf[DevicePollResult.Failed],
        polled.isEmpty
      )
    }
  }

  test("a handle past the code's lifetime is expired without asking GHE") {
    val harness = AuthHarness.create("device_flow_expired")
    harness.withSession { session =>
      for {
        seen   <- Ref.of[IO, List[String]](Nil)
        device <- stubDevice(List(GheDevicePoll.Pending), seen)
        short   = new GheDeviceAuth[IO] {
                  def requestDeviceCode: IO[Either[GheOAuthError, GheDeviceCode]] =
                    IO.pure(Right(code.copy(expiresIn = 0.seconds)))
                  def poll(deviceCode: String): IO[GheDevicePoll] = device.poll(deviceCode)
                }
        flow    = DeviceFlow.instance(short, oauth, Resource.pure(session), harness.cipher)
        start  <- flow.start.map(_.toOption.get)
        result <- flow.poll(start.handle)
        polled <- seen.get
      } yield expect.all(result == DevicePollResult.Expired, polled.isEmpty)
    }
  }

  test("start and outbound GHE calls never hold a database session") {
    val harness = AuthHarness.create("device_flow_no_db_during_ghe")
    harness.withSession { session =>
      for {
        active   <- Ref.of[IO, Int](0)
        acquired <- Ref.of[IO, Int](0)
        observed <- Ref.of[IO, List[Int]](Nil)
        tracked   = Resource.make(active.update(_ + 1) *> acquired.update(_ + 1).as(session))(_ =>
                    active.update(_ - 1)
                  )
        device = new GheDeviceAuth[IO] {
                   def requestDeviceCode: IO[Either[GheOAuthError, GheDeviceCode]] =
                     active.get.flatMap(n => observed.update(_ :+ n)).as(Right(code))
                   def poll(deviceCode: String): IO[GheDevicePoll] =
                     active.get
                       .flatMap(n => observed.update(_ :+ n))
                       .as(
                         GheDevicePoll.Granted(GheTokenResponse("ghu_dev", "bearer", "read:user"))
                       )
                 }
        checkingOAuth = new GheOAuth[IO] {
                          def authorizeUrl(state: String, challenge: String): Uri = ???
                          def exchangeCode(
                              code: String,
                              verifier: String
                          ): IO[Either[GheOAuthError, GheTokenResponse]]      = ???
                          def fetchViewer(accessToken: String): IO[GheViewer] =
                            active.get
                              .flatMap(n => observed.update(_ :+ n))
                              .as(GheViewer(88L, "devuser2"))
                        }
        flow         = DeviceFlow.instance(device, checkingOAuth, tracked, harness.cipher)
        start       <- flow.start.map(_.toOption.get)
        afterStart  <- acquired.get
        _           <- flow.poll(start.handle)
        duringGhe   <- observed.get
        totalLeases <- acquired.get
      } yield expect.all(
        afterStart == 0,
        duringGhe == List(0, 0, 0),
        totalLeases == 1
      )
    }
  }
}
