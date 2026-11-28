package horizon.db

import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite

/** That the runtime path into Postgres works at all: Skunk connecting to the same cluster
  * the migrations ran against, over the wire protocol rather than JDBC.
  */
object SessionsSuite extends SimpleIOSuite {

  private val database = TestPostgres.migrated("sessions")

  test("a pooled session can query the migrated schema") {
    Sessions
      .pooled(database.config)
      .use(_.use(_.unique(sql"SELECT count(*) FROM repo".query(int8))))
      .map(expect.same(0L, _))
  }

  test("a single session sees the schema the migrations left") {
    // `varchar(50)`, not `text` and not even bare `varchar`: Skunk aligns the declared
    // codec against the column type down to its length qualifier, and refuses a mismatch
    // rather than coercing. Worth knowing before writing statements — it is why the
    // schema's own `text` columns and this Flyway-owned `character varying(50)` need
    // different codecs.
    Sessions
      .single(database.config)
      .use {
        _.unique(
          sql"SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1"
            .query(varchar(50).opt)
        )
      }
      .map(expect.same(Some("4"), _))
  }
}
