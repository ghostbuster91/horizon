package horizon.telemetry

import scala.jdk.CollectionConverters.*

import cats.effect.Sync
import cats.syntax.flatMap.*
import org.slf4j.{Logger, LoggerFactory, MDC}

/** A named logger whose lines carry the fields of the context they are written in (ADR
  * 0032), as MDC entries: logback's text pattern prints them after the logger name, its
  * JSON encoder as an object of their own.
  *
  * `ambient` is where those fields come from: [[LogContext.current]] for `IO`, ZIO's own
  * log annotations for the API's `Task` side. Either way each line is one `delay` that
  * sets the MDC, writes, and restores it, so a field never outlives its line on a thread
  * another fiber runs on next.
  */
trait Log[F[_]] {
  def debug(message: => String): F[Unit]
  def info(message: => String): F[Unit]
  def warn(message: => String): F[Unit]
  def warn(message: => String, cause: Throwable): F[Unit]
  def error(message: => String): F[Unit]
  def error(message: => String, cause: Throwable): F[Unit]

  /** The same logger, with `fields` on every line on top of the ambient ones. */
  def withFields(fields: Map[String, String]): Log[F]
}

object Log {

  def instance[F[_]: Sync](name: String, ambient: F[Map[String, String]]): Log[F] =
    Instance(LoggerFactory.getLogger(name), ambient, Map.empty)

  private enum Level {
    case Debug, Info, Warn, Error
  }

  private final class Instance[F[_]] private (
      logger: Logger,
      ambient: F[Map[String, String]],
      fields: Map[String, String]
  )(using F: Sync[F])
      extends Log[F] {

    override def debug(message: => String): F[Unit]                  = emit(Level.Debug, message, None)
    override def info(message: => String): F[Unit]                   = emit(Level.Info, message, None)
    override def warn(message: => String): F[Unit]                   = emit(Level.Warn, message, None)
    override def warn(message: => String, cause: Throwable): F[Unit] =
      emit(Level.Warn, message, Some(cause))
    override def error(message: => String): F[Unit]                   = emit(Level.Error, message, None)
    override def error(message: => String, cause: Throwable): F[Unit] =
      emit(Level.Error, message, Some(cause))

    override def withFields(more: Map[String, String]): Log[F] =
      Instance(logger, ambient, fields ++ more)

    private def emit(level: Level, message: => String, cause: Option[Throwable]): F[Unit] =
      ambient.flatMap { context =>
        F.delay {
          if enabled(level) then {
            val outer = Option(MDC.getCopyOfContextMap)
            MDC.setContextMap((context ++ fields).asJava)
            try write(level, message, cause)
            finally outer.fold(MDC.clear())(MDC.setContextMap)
          }
        }
      }

    private def enabled(level: Level): Boolean = level match {
      case Level.Debug => logger.isDebugEnabled
      case Level.Info  => logger.isInfoEnabled
      case Level.Warn  => logger.isWarnEnabled
      case Level.Error => logger.isErrorEnabled
    }

    private def write(level: Level, message: String, cause: Option[Throwable]): Unit =
      (level, cause) match {
        case (Level.Debug, None)    => logger.debug(message)
        case (Level.Debug, Some(t)) => logger.debug(message, t)
        case (Level.Info, None)     => logger.info(message)
        case (Level.Info, Some(t))  => logger.info(message, t)
        case (Level.Warn, None)     => logger.warn(message)
        case (Level.Warn, Some(t))  => logger.warn(message, t)
        case (Level.Error, None)    => logger.error(message)
        case (Level.Error, Some(t)) => logger.error(message, t)
      }
  }

  private object Instance {
    def apply[F[_]: Sync](
        logger: Logger,
        ambient: F[Map[String, String]],
        fields: Map[String, String]
    ): Instance[F] = new Instance(logger, ambient, fields)
  }
}
