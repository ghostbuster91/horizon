package horizon.db

import java.io.EOFException
import java.util.concurrent.TimeoutException

import scala.annotation.nowarn
import scala.concurrent.duration.*

import cats.effect.{Deferred, IO, Ref}
import com.comcast.ip4s.{GenSocketAddress, IpAddress, SocketAddress}
import fs2.io.net.{Socket, SocketOption}
import fs2.{Chunk, Pipe, Stream}

/** A connection's TCP socket that fails once something written to it has gone unanswered for
  * `timeout`.
  *
  * This is what Skunk's `readTimeout` was meant to be, and what `TCP_USER_TIMEOUT` would do
  * if the JDK could set it. Skunk reads every connection continuously on a background
  * fiber, so a limit on each read is also a limit on how long a pooled session may sit idle.
  * Here the clock starts at a write and stops at the next byte read. An idle connection
  * waits forever, and one whose peer stopped answering fails `timeout` after the write
  * that got no answer. The failure surfaces the way any broken connection does: the read
  * raises, Skunk's reader fails the request in flight, and every later request on the
  * session fails at once.
  *
  * Any byte counts as the answer, because at this level nothing knows which bytes answer
  * which request. Bytes that only predate a request cannot stop its clock: Skunk sends a
  * request after it has read the reply to the previous one, and a read here stops the
  * clock before returning what it read.
  *
  * The socket is TCP, beneath TLS, so the TLS handshake and Postgres's startup exchange
  * are under the deadline too.
  */
private[db] final class ReplyDeadlineSocket private (
    underlying: Socket[IO],
    timeout: FiniteDuration,
    waiting: Ref[IO, ReplyDeadlineSocket.Waiting],
    failure: Deferred[IO, Throwable]
) extends Socket[IO] {

  import ReplyDeadlineSocket.{ReadSize, Waiting}

  /** Whether the connection is gone: the peer closed it, a read or write failed, or a write
    * went unanswered. Skunk's reader is always reading, so a connection that dies while
    * idle in the pool shows up here without anything being sent on it.
    */
  def failed: IO[Boolean] =
    failure.tryGet.map(_.isDefined)

  override def read(maxBytes: Int): IO[Option[Chunk[Byte]]] =
    ensureOpen *>
      waiting.get
        .flatMap(current => IO.race(expiry(current), underlying.read(maxBytes)).map(_.merge))
        .flatTap {
          case Some(bytes) if bytes.nonEmpty => answered
          case Some(_)                       => IO.unit
          case None                          => recordFailure(EOFException("Postgres closed the connection"))
        }
        .onError { case error => recordFailure(error) }

  override def write(bytes: Chunk[Byte]): IO[Unit] =
    ensureOpen *> (
      if bytes.isEmpty then IO.unit
      else
        // Raced against the deadline too: a write blocks once the send buffer is full, which is
        // what happens when the peer stops acknowledging.
        arm
          .flatMap(deadline => IO.race(expireAt(deadline), underlying.write(bytes)).void)
          .onError { case error => recordFailure(error) }
    )

  override def readN(numBytes: Int): IO[Chunk[Byte]] = {
    def go(read0: Chunk[Byte]): IO[Chunk[Byte]] =
      if read0.size >= numBytes then IO.pure(read0)
      else
        read(numBytes - read0.size).flatMap {
          case Some(bytes) => go(read0 ++ bytes)
          case None        => IO.pure(read0)
        }
    go(Chunk.empty)
  }

  override def reads: Stream[IO, Byte] =
    Stream.repeatEval(read(ReadSize)).unNoneTerminate.unchunks

  override def writes: Pipe[IO, Byte, Nothing] =
    _.chunks.foreach(write)

  override def endOfInput: IO[Unit] = underlying.endOfInput

  override def endOfOutput: IO[Unit] = underlying.endOfOutput

  override def peerAddress: GenSocketAddress = underlying.peerAddress

  override def address: GenSocketAddress = underlying.address

  override def supportedOptions: IO[Set[SocketOption.Key[?]]] = underlying.supportedOptions

  override def getOption[A](key: SocketOption.Key[A]): IO[Option[A]] =
    underlying.getOption(key)

  override def setOption[A](key: SocketOption.Key[A], value: A): IO[Unit] =
    underlying.setOption(key, value)

  @nowarn("cat=deprecation")
  override def isOpen: IO[Boolean] = underlying.isOpen

  @nowarn("cat=deprecation")
  override def localAddress: IO[SocketAddress[IpAddress]] = underlying.localAddress

  @nowarn("cat=deprecation")
  override def remoteAddress: IO[SocketAddress[IpAddress]] = underlying.remoteAddress

  /** Starts the clock unless a write is already unanswered, whose deadline stays: it is the
    * oldest one, and later writes do not show that the peer is still there.
    */
  private val arm: IO[FiniteDuration] =
    IO.monotonic.flatMap { now =>
      val deadline = now + timeout
      waiting.flatModify {
        case Waiting.Idle(armed) =>
          (Waiting.Pending(deadline), armed.complete(deadline).as(deadline))
        case pending: Waiting.Pending => (pending, IO.pure(pending.deadline))
      }
    }

  /** Stops the clock. The fresh `armed` is made only when there is a clock to stop, and
    * the update checks again, in case another read stopped it first.
    */
  private val answered: IO[Unit] =
    waiting.get.flatMap {
      case Waiting.Pending(_) =>
        IO.deferred[FiniteDuration]
          .flatMap(armed =>
            waiting.update {
              case Waiting.Pending(_) => Waiting.Idle(armed)
              case idle: Waiting.Idle => idle
            }
          )
      case Waiting.Idle(_) => IO.unit
    }

  private val ensureOpen: IO[Unit] =
    failure.tryGet.flatMap(_.fold(IO.unit)(IO.raiseError))

  private def recordFailure(error: Throwable): IO[Unit] =
    failure.complete(error).void

  /** For a read that starts idle, the clock may start while it is already waiting. */
  private def expiry(current: Waiting): IO[Nothing] =
    current match {
      case Waiting.Idle(armed)       => armed.get.flatMap(expireAt)
      case Waiting.Pending(deadline) => expireAt(deadline)
    }

  private def expireAt(deadline: FiniteDuration): IO[Nothing] =
    IO.monotonic.flatMap(now => IO.sleep((deadline - now).max(Duration.Zero))) *>
      IO.raiseError(TimeoutException(s"Postgres did not answer within $timeout"))
}

private[db] object ReplyDeadlineSocket {

  /** Skunk's own read size. */
  private val ReadSize: Int = 8192

  /** Whether a write is waiting for an answer, on `IO.monotonic`'s clock. */
  private enum Waiting {

    /** Nothing written since the last byte read. `armed` is completed with the deadline by
      * the write that starts the clock, which is how a read already waiting learns of it.
      */
    case Idle(armed: Deferred[IO, FiniteDuration])

    case Pending(deadline: FiniteDuration)
  }

  def wrap(socket: Socket[IO], timeout: FiniteDuration): IO[ReplyDeadlineSocket] =
    for {
      armed   <- IO.deferred[FiniteDuration]
      waiting <- IO.ref[Waiting](Waiting.Idle(armed))
      failure <- IO.deferred[Throwable]
    } yield new ReplyDeadlineSocket(socket, timeout, waiting, failure)
}
