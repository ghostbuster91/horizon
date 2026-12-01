package horizon.db

import cats.effect.{IO, Resource}
import fs2.io.net.SocketOption
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer
import skunk.Session

/** The Skunk session pool.
  *
  * Concretely `IO` rather than a polymorphic `F[_]`. There is one effect runtime in this
  * system and no prospect of a second, so tagless-final would add a type parameter to
  * every signature in exchange for an abstraction nothing uses.
  *
  * Telemetry is wired to otel4s's no-ops. Skunk wants a `Tracer` and a `Meter`; supplying
  * real ones is a deployment concern that belongs where the binary starts up, not buried
  * in a pool constructor — and a no-op here is honest about nothing exporting spans yet.
  */
object Sessions {

  private given Tracer[IO] = Tracer.noop
  private given Meter[IO]  = Meter.noop

  /** The pool itself is a `Resource`, and so is each session taken from it: the outer one
    * owns the connections, the inner one is a lease. Ingest takes one lease per job.
    */
  def pooled(config: DbConfig): Resource[IO, Resource[IO, Session[IO]]] =
    DbPasswords.instance(config).flatMap(pooled(config, _))

  /** A single session, for one-shot work such as a test or a CLI command. */
  def single(config: DbConfig): Resource[IO, Session[IO]] =
    DbPasswords
      .instance(config)
      .flatMap(passwords => Resource.eval(builder(config, passwords)))
      .flatMap(_.single)

  /** With the passwords given, rather than the ones [[DbConfig.auth]] names: for a test that
    * needs to see when a connection asks.
    */
  private[db] def pooled(
      config: DbConfig,
      passwords: DbPasswords[IO]
  ): Resource[IO, Resource[IO, Session[IO]]] =
    Resource.eval(builder(config, passwords)).flatMap(_.pooled(config.maxSessions))

  /** In `IO` because verifying TLS may read the root certificate file. Skunk evaluates the
    * credentials once per new connection, which is what an expiring token needs.
    */
  private def builder(config: DbConfig, passwords: DbPasswords[IO]): IO[Session.Builder[IO]] =
    DbTlsContext.ssl(config).map { ssl =>
      Session
        .Builder[IO]
        .withHost(config.host)
        .withPort(config.port)
        .withDatabase(config.database)
        .withSSL(ssl)
        .withSocketOptions(List(SocketOption.noDelay(true), SocketOption.keepAlive(true)))
        .withReadTimeout(config.readTimeout)
        .withCredentials(passwords.next.map(Session.Credentials(config.user, _)))
    }
}
