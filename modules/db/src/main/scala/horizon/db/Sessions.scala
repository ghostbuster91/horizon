package horizon.db

import java.util.concurrent.TimeoutException

import scala.concurrent.duration.{Duration, FiniteDuration}

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import com.comcast.ip4s.{Host, Port, SocketAddress}
import fs2.io.net.{Network, Socket}
import org.typelevel.otel4s.metrics.{Histogram, Meter}
import org.typelevel.otel4s.trace.Tracer
import skunk.net.protocol.{Describe, Parse}
import skunk.net.{Protocol, SSLNegotiation}
import skunk.util.{Namer, Otel, Pool, Recycler}
import skunk.{RedactionStrategy, Session, TypingStrategy}

/** The Skunk session pool.
  *
  * Concretely `IO` rather than a polymorphic `F[_]`. There is one effect runtime in this
  * system and no prospect of a second, so tagless-final would add a type parameter to
  * every signature in exchange for an abstraction nothing uses.
  *
  * Sessions are assembled here from Skunk's own parts (`Protocol`, `Session.fromProtocol`,
  * `Pool`) rather than by its `Session.Builder`, which opens its sockets itself and offers no
  * way to wrap one. Every connection's socket is a [[ReplyDeadlineSocket]], with
  * [[Keepalive]]'s timing, which together catch a Postgres that vanished without closing the
  * connection (a failover, a dropped NAT entry):
  *
  *   - A connection with nothing unacknowledged on it, idle in the pool or waiting on a
  *     statement the server received, fails within two minutes, by keepalive.
  *   - A request written to a peer that has already gone is retransmitted, not probed, for
  *     about 15 minutes. It fails after [[DbConfig.readTimeout]] instead, as does the pool's
  *     reset of a session given back to it.
  *
  * Skunk's own `readTimeout` is not used: its reader reads every connection continuously, so
  * it fails a session that has merely been idle that long.
  *
  * Skunk reports each statement as a span of `tracer` and its duration to `meter` (ADR
  * 0032). Both are otel4s's no-ops unless the role passes its own, which the server roles
  * do: a statement's span is then a child of the request's or job's that ran it.
  */
object Sessions {

  /** The pool itself is a `Resource`, and so is each session taken from it: the outer one
    * owns the connections, the inner one is a lease. Ingest takes one lease per job.
    */
  def pooled(
      config: DbConfig,
      tracer: Tracer[IO] = Tracer.noop[IO],
      meter: Meter[IO] = Meter.noop[IO]
  ): Resource[IO, Resource[IO, Session[IO]]] =
    DbPasswords.instance(config).flatMap(withPasswords(config, _, tracer, meter))

  /** A single session, for one-shot work such as a test or a CLI command: a pool of one,
    * as Skunk's own `single` is.
    */
  def single(config: DbConfig): Resource[IO, Session[IO]] =
    DbPasswords
      .instance(config)
      .flatMap(withPasswords(config.copy(maxSessions = 1), _))
      .flatten

  /** With the passwords given, rather than the ones [[DbConfig.auth]] names: for a test that
    * needs to see when a connection asks.
    */
  private[db] def withPasswords(
      config: DbConfig,
      passwords: DbPasswords[IO],
      tracer: Tracer[IO] = Tracer.noop[IO],
      meter: Meter[IO] = Meter.noop[IO]
  ): Resource[IO, Resource[IO, Session[IO]]] = {
    given Tracer[IO] = tracer
    given Meter[IO]  = meter
    for {
      address    <- Resource.eval(addressOf(config))
      ssl        <- Resource.eval(DbTlsContext.ssl(config))
      tls        <- ssl.toSSLNegotiationOptions[IO](None)
      describe   <- Resource.eval(Describe.Cache.empty[IO](CacheSize, CacheSize))
      opDuration <- Resource.eval(Otel.OpDurationHistogram[IO])
      connections = connection(config, address, passwords, tls, describe, opDuration)
      pool       <- Pool.of(connections, config.maxSessions)(recycler)
    } yield lease(pool, attempts = config.maxSessions + 1)
  }

  /** Skunk's defaults: statements checked against the schema, cached per pool (`describe`)
    * and parsed statements, cached per connection (`parse`).
    */
  private val CacheSize: Int = 2048

  private final case class Connection(session: Session[IO], socket: ReplyDeadlineSocket)

  private def connection(
      config: DbConfig,
      address: SocketAddress[Host],
      passwords: DbPasswords[IO],
      tls: Option[SSLNegotiation.Options[IO]],
      describe: Describe.Cache[IO],
      opDuration: Histogram[IO, Double]
  )(using Tracer[IO]): Resource[IO, Connection] =
    for {
      socket <- connect(address, config.readTimeout)
                  .evalTap(Keepalive.tune)
                  .evalMap(ReplyDeadlineSocket.wrap(_, config.readTimeout))
      namer    <- Resource.eval(Namer[IO])
      parse    <- Resource.eval(Parse.Cache.empty[IO](CacheSize))
      protocol <- Protocol[IO](
                    debug = false,
                    namer,
                    // Already open: its lifetime is this connection's, not the protocol's.
                    Resource.pure(socket),
                    tls,
                    describe,
                    parse,
                    readTimeout = Duration.Inf,
                    RedactionStrategy.OptIn,
                    opDuration
                  )
      // Asked for per connection, which is what an expiring IAM token needs (ADR 0017).
      password <- Resource.eval(passwords.next)
      _        <- Resource.eval(
             protocol.startup(
               config.user,
               config.database,
               password,
               Session.DefaultConnectionParameters
             )
           )
      session <- Resource.make(
                   Session.fromProtocol(
                     protocol,
                     namer,
                     TypingStrategy.BuiltinsOnly,
                     RedactionStrategy.OptIn
                   )
                 )(_ => socket.failed.ifM(IO.unit, protocol.cleanup))
    } yield Connection(session, socket)

  /** Skunk's full reset of a session given back to the pool (`UNLISTEN *`, `RESET ALL`), for
    * a connection that is still there. A failed one is closed, not reset.
    */
  private val recycler: Recycler[IO, Connection] =
    Recycler[IO, Connection](_.socket.failed.map(!_))
      .andAlso(Session.Recyclers.full[IO].contramap(_.session))

  /** A session from the pool whose connection has not failed.
    *
    * Skunk's pool checks a session only when it is given back, so a connection that died
    * while idle in the pool (keepalive gave up on it, the server restarted) would be handed
    * out, and the borrower's first statement would fail. One found failed here is given
    * back, which closes it, and another is taken. There are at most `maxSessions` idle ones,
    * so `maxSessions + 1` attempts reach a fresh connection. Nothing is sent to check:
    * Skunk's reader is always reading, so a dead connection has already been seen to fail.
    */
  private def lease(pool: Resource[IO, Connection], attempts: Int): Resource[IO, Session[IO]] =
    Resource.applyFull { poll =>
      def take(left: Int): IO[(Session[IO], Resource.ExitCase => IO[Unit])] =
        poll(pool.allocatedCase).flatMap { (connection, giveBack) =>
          connection.socket.failed.flatMap {
            case true if left > 1 =>
              // Closing a connection that has already failed may fail too; there is nothing
              // to learn from that.
              giveBack(Resource.ExitCase.Succeeded).attempt *> take(left - 1)
            case _ => IO.pure((connection.session, giveBack))
          }
        }
      take(attempts)
    }

  /** Connects to `address`, failing after `timeout` if TCP does not come up — e.g. when
    * SYN packets are dropped to a vanished peer, which Linux would otherwise retry for
    * ~2 minutes (`tcp_syn_retries`), before [[ReplyDeadlineSocket]] exists.
    */
  private def connect(
      address: SocketAddress[Host],
      timeout: FiniteDuration
  ): Resource[IO, Socket[IO]] =
    Resource.applyFull[IO, Socket[IO]] { poll =>
      val open                = Network[IO].connect(address, Keepalive.connectOptions).allocated
      val expire: IO[Nothing] =
        IO.sleep(timeout) *>
          IO.raiseError(
            TimeoutException(s"Postgres did not accept a connection within $timeout")
          )
      IO.ref[Option[IO[Unit]]](None).flatMap { opened =>
        val acquire: IO[(Socket[IO], IO[Unit])] =
          IO.uncancelable { innerPoll =>
            innerPoll(open).flatTap { case (_, close) => opened.set(Some(close)) }
          }
        val closeIfOpened: IO[Unit] =
          opened.getAndSet(None).flatMap(_.fold(IO.unit)(_.attempt.void))
        poll(IO.race(expire, acquire))
          .onCancel(closeIfOpened)
          .onError { case _ => closeIfOpened }
          .map {
            case Right((socket, _)) => (socket, (_: Resource.ExitCase) => closeIfOpened)
            case Left(nothing)      => nothing
          }
      }
    }

  private def addressOf(config: DbConfig): IO[SocketAddress[Host]] =
    (Host.fromString(config.host), Port.fromInt(config.port))
      .mapN(SocketAddress(_, _))
      .liftTo[IO](
        IllegalArgumentException(s"not a host and port: ${config.host}:${config.port}")
      )
}
