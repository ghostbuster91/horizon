package horizon.db

import java.sql.{Connection, PreparedStatement, ResultSet}

import cats.effect.{IO, Resource}

/** JDBC as a migration written in Scala uses it: on the connection Flyway hands it, inside
  * its transaction, each call an `IO`.
  */
private[db] object MigrationJdbc {

  def prepared(connection: Connection, sql: String): Resource[IO, PreparedStatement] =
    Resource.fromAutoCloseable(IO.blocking(connection.prepareStatement(sql)))

  def update(connection: Connection, sql: String): IO[Int] =
    prepared(connection, sql).use(statement => IO.blocking(statement.executeUpdate()))

  def query[A](connection: Connection, sql: String)(read: ResultSet => A): IO[Vector[A]] =
    prepared(connection, sql).use(statement => results(statement)(read))

  /** Runs a statement whose parameters are already set, and reads every row. */
  def results[A](statement: PreparedStatement)(read: ResultSet => A): IO[Vector[A]] =
    IO.blocking(statement.executeQuery())
      .bracket(drain(_)(read))(results => IO.blocking(results.close()))

  private def drain[A](results: ResultSet)(read: ResultSet => A): IO[Vector[A]] =
    IO.blocking(Iterator.continually(results).takeWhile(_.next()).map(read).toVector)
}
