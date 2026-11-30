package horizon.db

import cats.effect.{IO, Resource}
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
    Resource.eval(builder(config)).flatMap(_.pooled(config.maxSessions))

  /** A single session, for one-shot work such as a test or a CLI command. */
  def single(config: DbConfig): Resource[IO, Session[IO]] =
    Resource.eval(builder(config)).flatMap(_.single)

  /** In `IO` because verifying TLS may read the root certificate file. */
  private def builder(config: DbConfig): IO[Session.Builder[IO]] =
    DbTlsContext.ssl(config).map { ssl =>
      val base = Session
        .Builder[IO]
        .withHost(config.host)
        .withPort(config.port)
        .withDatabase(config.database)
        .withSSL(ssl)
      config.password.fold(base.withUser(config.user))(base.withUserAndPassword(config.user, _))
    }
}
