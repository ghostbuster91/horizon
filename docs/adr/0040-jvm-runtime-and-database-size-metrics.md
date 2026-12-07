# 0040: JVM runtime, Cats Effect runtime, and database size metrics

- **Status**: Accepted (extends [0032](0032-logging-context-and-telemetry.md))

## Context

With `HORIZON_OTEL_ENABLED=true`, ADR 0032 exported only application-level instruments
(`http.server.request.duration`, `horizon.ingest.*`, `horizon.artifact.*`, and Skunk's
`db.client.operation.duration`). Two operational questions could not be answered from
metrics alone:

1. **What the JVM and Cats Effect runtime are doing.** Without heap/non-heap pools,
   GC pause durations, direct/mapped buffers, threads, loaded classes, process CPU
   utilization, or Cats Effect compute-pool and starvation metrics, container RSS growth
   cannot be attributed to heap vs. metaspace vs. direct buffers vs. native memory, and
   tail-latency spikes cannot be ruled in or out as GC pauses or fiber starvation.
2. **How much disk space Postgres and each table use.** Managed Postgres (RDS) reports
   only free volume space, which shifts with storage autoscaling and hides which tables
   drive growth (e.g. `symbol_document`, `source_text_search`, `definition`, `symbol`).

OpenTelemetry's `opentelemetry-runtime-telemetry-java17` artifact emits the standard
`jvm.*` names, but every release remains `-alpha`, which violates Horizon's stable-only
dependency policy.

## Decision

1. **Horizon registers its own JVM runtime metrics in `horizon.telemetry.JvmMetrics`
   over `java.lang.management` and otel4s**, wired inside `Telemetry.sdk` so every server
   role (`horizon-api`, `horizon-worker`, `horizon-indexer`) emits them whenever
   `HORIZON_OTEL_ENABLED=true` and attaches nothing when telemetry is off:

   | Metric | Instrument | Unit | Attributes |
   | --- | --- | --- | --- |
   | `jvm.memory.used` | observable up-down counter | `By` | `jvm.memory.type` (`heap`/`non_heap`), `jvm.memory.pool.name` |
   | `jvm.memory.committed` | observable up-down counter | `By` | same |
   | `jvm.memory.limit` | observable up-down counter | `By` | same (omitted when `max < 0`) |
   | `jvm.memory.used_after_last_gc` | observable up-down counter | `By` | same (omitted when unavailable or `< 0`) |
   | `jvm.gc.duration` | histogram (`[0.01, 0.1, 1, 10]`) | `s` | `jvm.gc.name`, `jvm.gc.action` |
   | `jvm.buffer.memory.used` | observable up-down counter | `By` | `jvm.buffer.pool.name` |
   | `jvm.thread.count` | observable up-down counter | `{thread}` | `jvm.thread.daemon` (bool), `jvm.thread.state` (lowercase) |
   | `jvm.class.count` | observable up-down counter | `{class}` | |
   | `jvm.cpu.recent_utilization` | observable gauge | `1` | (omitted when `< 0.0`) |

   All eight observable instruments share one `meter.batchCallback` (one `Dispatcher`).
   `jvm.gc.duration` listens for `GarbageCollectionNotificationInfo` notifications on
   each `GarbageCollectorMXBean` implementing `NotificationEmitter`, converts milliseconds
   to seconds, and records via `Dispatcher#unsafeRunAndForget` so the JVM notification
   thread is never blocked. Listeners are removed on `Resource` release before the OTel
   SDK closes. Thread states are sampled with `ThreadMXBean#getThreadInfo(ids, 0)` so
   no stack traces are captured.

2. **Cats Effect runtime metrics are registered alongside `JvmMetrics` in `Telemetry.sdk`**
   via `otel4s-instrumentation-metrics` (`IORuntimeMetrics.register` against the
   entrypoint `IOApp`'s `runtime.metrics` with `IORuntimeMetrics.Config.default`),
   reporting CPU starvation and work-stealing thread pool metrics
   (`cats.effect.runtime.*`). Passing `Option(runtime).map(_.metrics)` from the
   entrypoint `IOApp` (`horizon.cli.Main`, `horizon.api.Main`, `horizon.ingest.Main`)
   avoids reading a null `runtime` from a delegated `IOApp`.

3. **The worker role alone reports PostgreSQL database and per-table sizes**
   (`horizon.ingest.DbSizeMetrics`):

   | Metric | Instrument | Unit | Attributes | Source |
   | --- | --- | --- | --- | --- |
   | `horizon.db.size` | observable gauge | `By` | | `pg_database_size(current_database())` |
   | `horizon.db.table.size` | observable gauge | `By` | `db.collection.name` | `SUM(pg_total_relation_size(oid))` per root table in `current_schema()` |

   - **Partition rollup:** Child partitions (such as `symbol_document_p00`..`symbol_document_p15`)
     are rolled up to their root parent table through `pg_inherits` so `symbol_document`
     appears as a single `db.collection.name` series with its full size (heap, indexes,
     and TOAST) rather than 16 partial slices.
   - **Single session, no root traces, bounded timeout, fail-open:** Both catalogue
     queries run in one `meter.batchCallback` on one borrowed pool session inside
     `tracer.noopScope` (preventing a root trace every collection cycle) with a 5-second
     timeout. Failures are logged at warning and skip recording without failing metric
     export.
   - **Shutdown ordering:** `DbSizeMetrics.register` is acquired inside
     `horizon.ingest.Main`'s `resources(...).use` block (after `Sessions.pooled`), so its
     callback unregisters before the Skunk session pool and the OTel SDK shut down.

## Consequences

- Zero `-alpha` runtime dependencies are introduced; `otel4s-instrumentation-metrics` is
  pinned to the same stable `otel4sVersion` as `otel4s-oteljava`.
- With `HORIZON_OTEL_ENABLED` unset or false, neither `JvmMetrics`, `IORuntimeMetrics`,
  nor `DbSizeMetrics` attaches MXBean listeners, callbacks, or Postgres queries.
- `DbSizeMetrics` lives in `modules/ingest`, keeping `modules/telemetry` free of Skunk
  and `modules/db` free of query logic.
- In `horizon-api`, `IORuntimeMetrics` reflects the Cats Effect runtime (resolvers and
  `Dispatcher`), while HTTP/GraphQL orchestration runs on ZIO's runtime.
- If a deployment runs multiple `horizon-worker` replicas, each reports the same
  database-wide gauges; dashboards should aggregate across instances with `avg`/`max`
  rather than `sum`.
