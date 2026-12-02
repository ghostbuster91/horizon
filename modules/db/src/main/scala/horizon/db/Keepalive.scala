package horizon.db

import java.net.{InetAddress, Socket as JavaSocket}
import javax.net.SocketFactory

import cats.effect.IO
import cats.syntax.all.*
import fs2.io.net.{Socket, SocketOption}
import jdk.net.ExtendedSocketOptions

/** TCP keepalive, tuned, for every connection to Postgres, by Skunk ([[Sessions]]) and by
  * pgjdbc ([[KeepaliveSocketFactory]]) alike.
  *
  * Keepalive notices a peer that vanished without a FIN or RST while nothing is in flight:
  * an idle connection, or one whose request the server received and is still working on.
  * Linux's default waits two hours before the first probe. Here it probes after a minute
  * of silence, every 10 seconds, and fails the socket after six unanswered probes, two
  * minutes in all. A probe a minute also keeps any connection-tracking hop in between from
  * expiring the flow.
  *
  * Keepalive cannot notice a peer that vanished before something written to it was
  * acknowledged: Linux sends no probes while data is unacknowledged, and retransmits it
  * instead, for about 15 minutes (`tcp_retries2`). That case is [[ReplyDeadlineSocket]]'s.
  *
  * The timing options are set only where the platform has them. JDK 21 has them on Linux
  * and macOS but not on Windows, where the kernel's own timing applies.
  */
private[db] object Keepalive {

  private val timing: List[(java.net.SocketOption[Integer], Integer)] =
    List(
      ExtendedSocketOptions.TCP_KEEPIDLE     -> Integer.valueOf(60),
      ExtendedSocketOptions.TCP_KEEPINTERVAL -> Integer.valueOf(10),
      ExtendedSocketOptions.TCP_KEEPCOUNT    -> Integer.valueOf(6)
    )

  /** What a socket is connected with. The timing comes after, from [[tune]], once the
    * socket can say which options it supports.
    */
  val connectOptions: List[SocketOption] =
    List(SocketOption.noDelay(true), SocketOption.keepAlive(true))

  def tune(socket: Socket[IO]): IO[Unit] =
    socket.supportedOptions.flatMap(supported =>
      timing
        .filter((option, _) => supported.contains(option))
        .traverse_((option, value) => socket.setOption(option, value))
    )

  /** The same, for a `java.net.Socket`, inside pgjdbc's blocking connect. */
  private[db] def tuneBlocking(socket: JavaSocket): JavaSocket = {
    socket.setKeepAlive(true)
    val supported = socket.supportedOptions()
    timing
      .filter((option, _) => supported.contains(option))
      .foreach { (option, value) =>
        val _ = socket.setOption(option, value)
      }
    socket
  }
}

/** Sockets for pgjdbc (Flyway's connections), with [[Keepalive]]'s timing.
  *
  * pgjdbc has no keepalive timing of its own, only `tcpKeepAlive`, which switches keepalive
  * on or off after connecting: [[DbConfig.jdbcUrl]] sets both, naming this class as its
  * `socketFactory`. pgjdbc instantiates it by name and calls only `createSocket()`; the
  * other four are `SocketFactory`'s contract.
  */
final class KeepaliveSocketFactory extends SocketFactory {

  private val default: SocketFactory = SocketFactory.getDefault

  override def createSocket(): JavaSocket =
    Keepalive.tuneBlocking(default.createSocket())

  override def createSocket(host: String, port: Int): JavaSocket =
    Keepalive.tuneBlocking(default.createSocket(host, port))

  override def createSocket(
      host: String,
      port: Int,
      localHost: InetAddress,
      localPort: Int
  ): JavaSocket =
    Keepalive.tuneBlocking(default.createSocket(host, port, localHost, localPort))

  override def createSocket(host: InetAddress, port: Int): JavaSocket =
    Keepalive.tuneBlocking(default.createSocket(host, port))

  override def createSocket(
      address: InetAddress,
      port: Int,
      localAddress: InetAddress,
      localPort: Int
  ): JavaSocket =
    Keepalive.tuneBlocking(default.createSocket(address, port, localAddress, localPort))
}
