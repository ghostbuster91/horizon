package horizon.db

/** How to reach Postgres.
  *
  * Skunk speaks the Postgres wire protocol directly, so it wants the parts rather than a
  * JDBC URL — and the migration runner, which is JDBC because Flyway is, wants the URL.
  * Both come from here so there is one place that knows where the database is.
  */
final case class DbConfig(
    host: String,
    port: Int,
    database: String,
    user: String,
    /** Absent for `trust` authentication, which is how the test cluster runs. A deployed
      * Horizon always has one.
      */
    password: Option[String],
    /** Size of the session pool.
      *
      * Ingest is one session per job doing long transactions; the API is many short
      * queries. They are the same binary in two roles (spec §4), so the roles configure
      * this differently rather than sharing a number.
      */
    maxSessions: Int = 10
) {
  def jdbcUrl: String = s"jdbc:postgresql://$host:$port/$database"
}
