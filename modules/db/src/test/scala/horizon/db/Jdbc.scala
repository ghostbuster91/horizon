package horizon.db

import java.sql.{Connection, ResultSet}

import scala.util.Using

/** Plain JDBC, because this module has deliberately not chosen a query library yet
  * (see `Migrations`). Terse enough that the tests read as SQL plus assertions.
  */
object Jdbc {

  extension (connection: Connection) {

    def exec(sql: String, args: Any*): Int =
      prepared(sql, args)(_.executeUpdate())

    /** For an INSERT … RETURNING id. */
    def insertId(sql: String, args: Any*): Long =
      queryOne(sql, args*)(_.getLong(1))

    def queryOne[A](sql: String, args: Any*)(read: ResultSet => A): A =
      query(sql, args*)(read).headOption
        .getOrElse(throw AssertionError(s"query returned no rows: $sql"))

    def query[A](sql: String, args: Any*)(read: ResultSet => A): Vector[A] =
      prepared(sql, args) { statement =>
        Using.resource(statement.executeQuery()) { results =>
          val rows = Vector.newBuilder[A]
          while results.next() do {
            val _ = rows.addOne(read(results))
          }
          rows.result()
        }
      }

    def count(sql: String, args: Any*): Long =
      queryOne(sql, args*)(_.getLong(1))

    private def prepared[A](sql: String, args: Seq[Any])(use: java.sql.PreparedStatement => A): A =
      Using.resource(connection.prepareStatement(sql)) { statement =>
        args.zipWithIndex.foreach { (arg, index) =>
          statement.setObject(index + 1, arg.asInstanceOf[Object])
        }
        use(statement)
      }
  }
}
