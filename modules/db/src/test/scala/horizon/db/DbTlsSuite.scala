package horizon.db

import javax.net.ssl.SSLHandshakeException

import scala.concurrent.duration.*

import cats.effect.IO
import fs2.concurrent.SignallingRef
import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite

/** `DbTls` against a server that, like RDS by default, accepts TLS connections only. Its
  * certificate names `localhost` and nothing else, and comes from an authority only
  * [[TestPostgres.TlsServer.rootCert]] knows.
  *
  * Both ways in are checked, Skunk for the runtime and JDBC for Flyway's migrations,
  * because they verify the server with different code.
  */
object DbTlsSuite extends SimpleIOSuite {

  private val server = TestPostgres.tlsOnly("db_tls")

  private val verified = DbTls.VerifyFull(Some(server.rootCert))

  private def skunkSays(config: DbConfig): IO[Either[Throwable, Boolean]] =
    Sessions
      .single(config)
      .use(_.unique(sql"SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()".query(bool)))
      .attempt

  private def migrate(config: DbConfig): IO[Either[Throwable, Int]] =
    Migrations.run(config).map(_.applied).attempt

  private def causes(failure: Throwable): List[Throwable] =
    List.unfold(Option(failure))(_.map(t => (t, Option(t.getCause).filterNot(_ eq t))))

  private def handshakeFailure(result: Either[Throwable, ?], detail: String): Boolean =
    result.left.exists(failure =>
      causes(failure).exists {
        case handshake: SSLHandshakeException => handshake.getMessage.contains(detail)
        case _                                => false
      }
    )

  test("verify-full with the server's authority connects encrypted, by Skunk and by JDBC") {
    val config = server.config("localhost", verified)
    for {
      skunk   <- skunkSays(config)
      applied <- migrate(config)
    } yield expect.same(Right(true), skunk) and expect(applied.exists(_ > 0), applied.toString)
  }

  test("verify-full refuses a certificate that does not name the host") {
    val config = server.config("127.0.0.1", verified)
    for {
      skunk <- skunkSays(config)
      jdbc  <- migrate(config)
    } yield expect(handshakeFailure(skunk, "127.0.0.1"), skunk.toString) and
      expect(jdbc.isLeft, jdbc.toString)
  }

  test("verify-full refuses a server whose authority is not trusted") {
    val config = server.config("localhost", DbTls.VerifyFull(None))
    for {
      skunk <- skunkSays(config)
      jdbc  <- migrate(config)
    } yield expect(handshakeFailure(skunk, "PKIX"), skunk.toString) and
      expect(jdbc.isLeft, jdbc.toString)
  }

  test("disable is refused by a server that requires TLS") {
    val config = server.config("localhost", DbTls.Disabled)
    for {
      skunk <- skunkSays(config)
      jdbc  <- migrate(config)
    } yield expect(skunk.isLeft, skunk.toString) and expect(jdbc.isLeft, jdbc.toString)
  }

  test("verify-full fails after the read timeout when a silent peer stops answering") {
    val readTimeout = 1.second
    val backendPid  = sql"SELECT pg_backend_pid()".query(int4)
    val baseConfig  = server.config("localhost", verified)
    SignallingRef[IO, Boolean](false)
      .flatMap { silent =>
        SessionsSuite.silencingProxy(baseConfig.port, silent).use { proxyPort =>
          val config =
            baseConfig.copy(port = proxyPort, maxSessions = 1, readTimeout = readTimeout)
          Sessions.pooled(config).use { pool =>
            for {
              before   <- pool.use(_.unique(backendPid))
              _        <- silent.set(true)
              inFlight <- pool.use(_.unique(backendPid)).attempt.timed
              startup  <- pool.use(_.unique(backendPid)).attempt.timed
              _        <- silent.set(false)
              after    <- pool.use(_.unique(backendPid))
            } yield expect(SessionsSuite.timedOut(inFlight._2), inFlight._2.toString) and
              expect(
                inFlight._1 >= readTimeout && inFlight._1 < 10.seconds,
                inFlight._1.toString
              ) and
              expect(SessionsSuite.timedOut(startup._2), startup._2.toString) and
              expect(startup._1 < 10.seconds, startup._1.toString) and
              expect(after != before)
          }
        }
      }
      .timeout(1.minute)
  }
}
