package horizon.db

import java.io.EOFException
import java.net.StandardSocketOptions
import java.util.concurrent.TimeoutException

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.concurrent.SignallingRef
import fs2.io.net.{Network, Socket}
import fs2.{Chunk, Stream}
import jdk.net.ExtendedSocketOptions
import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite

/** That the runtime path into Postgres works at all: Skunk connecting to the same cluster
  * the migrations ran against, over the wire protocol rather than JDBC. And that a
  * connection is failed when Postgres stops answering, but never for merely being idle.
  */
object SessionsSuite extends SimpleIOSuite {

  private val database = TestPostgres.migrated("sessions")

  private val backendPid = sql"SELECT pg_backend_pid()".query(int4)

  test("a pooled session can query the migrated schema") {
    Sessions
      .pooled(database.config)
      .use(_.use(_.unique(sql"SELECT count(*) FROM repo".query(int8))))
      .map(expect.same(0L, _))
  }

  test("a single session sees the schema the migrations left") {
    // `varchar(50)`, not `text` and not even bare `varchar`: Skunk aligns the declared
    // codec against the column type down to its length qualifier, and refuses a mismatch
    // rather than coercing. Worth knowing before writing statements — it is why the
    // schema's own `text` columns and this Flyway-owned `character varying(50)` need
    // different codecs.
    Sessions
      .single(database.config)
      .use {
        _.unique(
          sql"SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1"
            .query(varchar(50).opt)
        )
      }
      .map(expect.same(Some("14"), _))
  }

  test("a pooled session idle for longer than the read timeout is still the same session") {
    val config = database.config.copy(maxSessions = 1, readTimeout = 500.millis)
    Sessions.pooled(config).use { pool =>
      for {
        first  <- pool.use(_.unique(backendPid))
        _      <- IO.sleep(1500.millis)
        second <- pool.use(_.unique(backendPid))
      } yield expect.same(first, second)
    }
  }

  test("a connection that died idle in the pool is replaced, not handed out") {
    val config = database.config.copy(maxSessions = 1)
    Sessions.pooled(config).use { pool =>
      for {
        first <- pool.use(_.unique(backendPid))
        _     <- Sessions
               .single(database.config)
               .use(_.unique(sql"SELECT pg_terminate_backend($int4, 5000)".query(bool))(first))
        // For the pooled connection's reader to see the server close it.
        _      <- IO.sleep(500.millis)
        second <- pool.use(_.unique(backendPid))
      } yield expect(first != second)
    }
  }

  test("a request that goes unanswered fails after the read timeout, as does a new connection") {
    val readTimeout = 1.second
    SignallingRef[IO, Boolean](false)
      .flatMap { silent =>
        silencingProxy(database.config.port, silent).use { proxyPort =>
          val config =
            database.config.copy(port = proxyPort, maxSessions = 1, readTimeout = readTimeout)
          Sessions.pooled(config).use { pool =>
            for {
              before   <- pool.use(_.unique(backendPid))
              _        <- silent.set(true)
              inFlight <- pool.use(_.unique(backendPid)).attempt.timed
              startup  <- pool.use(_.unique(backendPid)).attempt.timed
              _        <- silent.set(false)
              after    <- pool.use(_.unique(backendPid))
            } yield expect(timedOut(inFlight._2), inFlight._2.toString) and
              expect(
                inFlight._1 >= readTimeout && inFlight._1 < 10.seconds,
                inFlight._1.toString
              ) and
              expect(timedOut(startup._2), startup._2.toString) and
              expect(startup._1 < 10.seconds, startup._1.toString) and
              expect(after != before)
          }
        }
      }
      .timeout(1.minute)
  }

  test("Skunk's sockets and pgjdbc's probe after a minute of silence") {
    val skunk =
      Network[IO]
        .connect(
          SocketAddress(ip"127.0.0.1", portOf(database.config.port)),
          Keepalive.connectOptions
        )
        .evalTap(Keepalive.tune)
        .use(socket =>
          (
            socket.getOption(StandardSocketOptions.SO_KEEPALIVE),
            socket.getOption(ExtendedSocketOptions.TCP_KEEPIDLE)
          ).tupled
        )
    val pgjdbc =
      Resource
        .fromAutoCloseable(IO.blocking(KeepaliveSocketFactory().createSocket()))
        .use(socket =>
          IO.blocking(
            (
              Option(socket.getOption(StandardSocketOptions.SO_KEEPALIVE)),
              Option(socket.getOption(ExtendedSocketOptions.TCP_KEEPIDLE))
            )
          )
        )
    val probing = (Some(java.lang.Boolean.TRUE), Some(Integer.valueOf(60)))
    (skunk, pgjdbc).mapN((s, p) => expect.same(probing, s) and expect.same(probing, p))
  }

  test("ReplyDeadlineSocket ignores empty writes and fails fast after EOF") {
    Network[IO].bind(SocketAddress(ip"127.0.0.1", port"0")).use { server =>
      val peer =
        server.accept
          .evalMap(conn =>
            IO.sleep(400.millis) *>
              conn.write(Chunk.array(Array[Byte](42))) *>
              conn.endOfOutput
          )
          .take(1)
          .compile
          .drain
          .background
      peer.use { _ =>
        Network[IO]
          .connect(server.address)
          .evalMap(ReplyDeadlineSocket.wrap(_, 150.millis))
          .use { socket =>
            for {
              // An empty write must not start the 150ms deadline; the peer waits 400ms.
              _          <- socket.write(Chunk.empty)
              first      <- socket.read(1)
              eof        <- socket.read(1)
              isFailed   <- socket.failed
              writeAfter <- socket.write(Chunk.array(Array[Byte](1))).attempt
              readAfter  <- socket.read(1).attempt
            } yield expect.all(
              first.contains(Chunk.array(Array[Byte](42))),
              eof.isEmpty,
              isFailed,
              writeAfter.left.exists(_.isInstanceOf[EOFException]),
              readAfter.left.exists(_.isInstanceOf[EOFException])
            )
          }
      }
    }
  }

  private[db] def timedOut(result: Either[Throwable, ?]): Boolean =
    result.left.exists(error =>
      LazyList
        .iterate(error)(_.getCause)
        .takeWhile(_ != null)
        .exists(_.isInstanceOf[TimeoutException])
    )

  /** A TCP proxy to Postgres that, while `silent` is set, passes nothing on either way and
    * closes nothing: to its client, a server that vanished without closing the connection.
    * Without it that takes dropping packets, as root.
    */
  private[db] def silencingProxy(
      port: Int,
      silent: SignallingRef[IO, Boolean]
  ): Resource[IO, Int] = {
    val upstream                                         = SocketAddress(ip"127.0.0.1", portOf(port))
    def pass(from: Socket[IO], to: Socket[IO]): IO[Unit] =
      from.reads.chunks.evalFilterNot(_ => silent.get).foreach(to.write).compile.drain
    for {
      server <- Network[IO].bind(SocketAddress(ip"127.0.0.1", port"0"))
      _      <- server.accept
             .map(client =>
               Stream
                 .resource(Network[IO].connect(upstream))
                 .evalMap(postgres => pass(client, postgres).race(pass(postgres, client)).void)
             )
             .parJoinUnbounded
             .compile
             .drain
             .background
    } yield server.address.asIpUnsafe.port.value
  }

  private def portOf(port: Int): Port =
    Port.fromInt(port).getOrElse(unexpected(s"not a port: $port"))
}
