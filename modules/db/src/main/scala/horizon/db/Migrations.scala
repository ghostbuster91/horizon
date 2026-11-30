package horizon.db

import javax.sql.DataSource

import cats.effect.IO
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException

/** Applies the SQL migrations in `db/migration` to a Postgres database.
  *
  * Flyway rather than a hand-rolled runner, for two reasons that are not "it is the
  * default". The first is that `api` and `worker` are the same binary in two roles (spec
  * §4) and both will start at once, so migration needs a lock that makes the loser wait
  * rather than race; the second is the checksum over applied scripts, which turns "someone
  * edited V1 after it shipped" into an error instead of a database that no longer matches
  * its own history. Both are easy to write and easy to write *subtly wrong*.
  *
  * The schema is the contract between the ingest worker and the API, and this module
  * deliberately stops there: no connection pool, no query layer, no effect type. Those
  * choices belong to the code that runs queries, and nothing about the DDL depends on them.
  */
object Migrations {

  /** Where the migration scripts live, inside this module's jar. */
  val Location: String = "classpath:db/migration"

  /** What a migration run did, and where the schema stands afterwards.
    *
    * [[schemaVersion]] is the version the database is *at* once the run finishes, not the
    * version this run migrated to — those differ for the common case of a no-op run, and
    * the useful thing to log on startup is the former.
    */
  final case class Summary(applied: Int, schemaVersion: Option[String])

  /** Migrates a database reached through an existing [[DataSource]]. */
  def run(dataSource: DataSource): Summary =
    migrate(Flyway.configure().dataSource(dataSource))

  /** Migrates a database by URL — for the startup path, which runs before any pool exists,
    * and for tests.
    */
  def run(jdbcUrl: String, user: String, password: String): Summary =
    migrate(Flyway.configure().dataSource(jdbcUrl, user, password))

  /** Migrates a database described by [[DbConfig]] on the blocking pool.
    *
    * One password for the whole run, made just before it. With IAM authentication that is
    * a token Flyway's connections must all open within 15 minutes of, which a migration run
    * at startup does.
    */
  def run(config: DbConfig): IO[Summary] =
    DbPasswords
      .instance(config)
      .use(_.next)
      .flatMap(password => IO.blocking(run(config.jdbcUrl, config.user, password.getOrElse(""))))

  private def migrate(
      configuration: org.flywaydb.core.api.configuration.FluentConfiguration
  ): Summary = {
    val flyway = configuration
      .locations(Location)
      // Horizon has no legitimate reason to be able to drop its own schema. The symbol
      // graph is rebuildable from the retained uploads (§3), but only for release
      // snapshots, so a `clean` would be an unrecoverable loss of branch-head data.
      .cleanDisabled(true)
      // Refuse to run against a database whose applied history does not match the scripts
      // we shipped, rather than adding to it.
      .validateOnMigrate(true)
      // An empty database is migrated from scratch; there is no pre-Flyway schema to
      // adopt, and `baselineOnMigrate` would paper over pointing at the wrong database.
      .baselineOnMigrate(false)
      .load()

    val result = flyway.migrate()
    Summary(
      applied = result.migrationsExecuted,
      schemaVersion = Option(flyway.info().current())
        .flatMap(current => Option(current.getVersion))
        .map(_.getVersion)
    )
  }

  /** Thrown by [[run]] when migration fails. Re-exported so callers need not import
    * Flyway's own exception type to catch it.
    */
  type Failure = FlywayException
}
