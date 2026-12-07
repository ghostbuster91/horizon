package horizon.ingest

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import org.typelevel.otel4s.Attribute
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.telemetry.{Log, Telemetry}

/** Database and per-table size gauges recorded by the worker role (ADR 0040).
  *
  * Registered as a single `meter.batchCallback` so both catalogue queries run on one
  * borrowed session per OTel collection cycle, under `tracer.noopScope` (no root trace
  * every minute) and a bounded timeout so a slow database cannot stall metric export.
  * Partitioned tables (such as `symbol_document`'s 16 hash partitions) are rolled up to
  * their root table name.
  *
  * Does nothing when telemetry is disabled (`meter.meta.isEnabled == false`).
  */
object DbSizeMetrics {

  val DefaultTimeout: FiniteDuration = 5.seconds

  private val CollectionAttr: String = "db.collection.name"

  def register(
      sessions: Resource[IO, Session[IO]],
      telemetry: Telemetry,
      logger: Log[IO],
      timeout: FiniteDuration = DefaultTimeout
  ): Resource[IO, Unit] =
    Resource
      .eval(telemetry.meter.meta.isEnabled)
      .ifM(
        telemetry.meter.batchCallback.of(
          telemetry.meter
            .observableGauge[Long]("horizon.db.size")
            .withUnit("By")
            .withDescription("Total disk space used by the Horizon PostgreSQL database.")
            .createObserver,
          telemetry.meter
            .observableGauge[Long]("horizon.db.table.size")
            .withUnit("By")
            .withDescription(
              "Total disk space used by each table (heap, indexes and TOAST), with partitions rolled up to their parent."
            )
            .createObserver
        ) { (dbSize, tableSize) =>
          val sample =
            telemetry.tracer.noopScope {
              sessions
                .use { session =>
                  val queries = DbSizeQueries.sql(session)
                  for {
                    total  <- queries.databaseSize
                    tables <- queries.tableSizes
                  } yield (total, tables)
                }
                .timeout(timeout)
            }
          sample
            .flatMap { case (total, tables) =>
              dbSize.record(total) *>
                tables.traverse_(t => tableSize.record(t.bytes, Attribute(CollectionAttr, t.name)))
            }
            .handleErrorWith { err =>
              logger.warn(s"Failed to collect database size metrics: ${err.getMessage}", err)
            }
        },
        Resource.unit
      )
}

private final case class TableSize(name: String, bytes: Long)

private final class DbSizeQueries private (session: Session[IO]) {

  def databaseSize: IO[Long] =
    session.unique(DbSizeStatements.databaseSize)

  def tableSizes: IO[List[TableSize]] =
    session.execute(DbSizeStatements.tableSizes)
}

private object DbSizeQueries {
  def sql(session: Session[IO]): DbSizeQueries = new DbSizeQueries(session)
}

private object DbSizeStatements {

  val databaseSize: Query[Void, Long] =
    sql"SELECT pg_database_size(current_database())".query(int8)

  val tableSizes: Query[Void, TableSize] =
    sql"""WITH RECURSIVE rel_root AS (
            SELECT c.oid, c.oid AS root_oid
              FROM pg_class c
              JOIN pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname = current_schema()
               AND c.relkind = 'r'
            UNION ALL
            SELECT r.oid, i.inhparent
              FROM rel_root r
              JOIN pg_inherits i ON i.inhrelid = r.root_oid
          ),
          leaf_to_root AS (
            SELECT DISTINCT ON (r.oid) r.oid, r.root_oid
              FROM rel_root r
             WHERE NOT EXISTS (
               SELECT 1 FROM pg_inherits i WHERE i.inhrelid = r.root_oid
             )
          )
          SELECT root.relname::text,
                 COALESCE(SUM(pg_total_relation_size(l.oid)), 0)::bigint
            FROM leaf_to_root l
            JOIN pg_class root ON root.oid = l.root_oid
           GROUP BY root.relname
           ORDER BY root.relname"""
      .query(text ~ int8)
      .to[TableSize]
}
