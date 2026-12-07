# 0032: Log lines carry their request's or job's context, and telemetry goes through otel4s

- **Status**: Accepted

## Context

Horizon logged little, and nothing it logged said which request or job a line belonged to.
The API wrote no line per request. The worker logged an ingest job only when the whole
`runOnce` failed, and never what a finished job did. Lines were plain SLF4J calls, each
wrapped in `IO(...)`, and nothing used SLF4J's MDC.

The MDC cannot just be set at the start of a request. It is a thread local, and both
runtimes move a fiber between threads at every async boundary: a field set once would
end up on some other fiber's lines. The API also crosses runtimes. Caliban runs requests as
ZIO `Task`s, and every resolver runs its `IO` through a `Dispatcher` (`Bridge.task`), which
starts a new fiber that inherits nothing from the request.

Skunk 1.0 reports every statement through otel4s 0.16 (a `Tracer` and a `Meter`), and
`Sessions` gave it no-ops. So the tracing API was already on the classpath and already
called on every query.

## Decision

1. **A line's context is fiber-scoped, and goes into the MDC only while the line is
   written.** `horizon.telemetry.LogContext` is an `IOLocal` of fields. `Log` reads it
   along with the current span, then sets the MDC, writes the line and restores the MDC,
   all in one `delay`. A fiber forked inside a scope inherits its fields. On the API's
   `Task` side the request's fields are its ZIO log annotations, which every fiber it
   forks inherits, Caliban's batched `DataSource`s included. `Bridge.task` puts them back
   into the `LogContext`, and the span into otel4s's context (`Tracer.childScope`), for
   the `IO` it runs. Field names are shared by every role (`Correlation.Fields`).
2. **Every HTTP request is named, logged, traced and measured** (`RequestTelemetry`,
   outermost in the API's middleware). A caller's `X-Request-Id` is kept if it is at most
   128 characters of `[A-Za-z0-9._:-]`. Otherwise Horizon makes its own. Either way the id
   goes back on the response, because it is written into every line and must not let a
   caller write the log. Each request is one server span, joining the caller's trace when
   it sends a W3C `traceparent`, and gets one line once answered: method, path (never the
   query string, since `/callback`'s carries an OAuth code), status and time. Probes log at
   debug. `http.server.request.duration` is recorded by route, with every unknown path
   counted under `unmatched` so a scan cannot create a series per path.
3. **Every claimed ingest job is one root span and one summary line.** Its lines carry
   `job_id`, `upload_id`, `attempt` and `worker`, plus `repo` and `commit` once the upload
   is read. When the job lands, one line says how: ready with its counts, kept, requeued,
   failed permanently or with attempts exhausted, released, or claim lost. It is a warning
   when the job did not succeed. `horizon.ingest.job.duration` (by outcome) and
   `horizon.ingest.documents` are recorded with it.
4. **Every claimed artifact job is one root span and one summary line too**, in the
   artifact indexer (`horizon indexer`, ADR 0037), added after the first two roles. The
   span, `artifact.index`, carries the Maven coordinates, the attempt and how the job
   landed (`uploaded`, `retry`, `failed` or `unsupported`), with a child per stage:
   `claim`, `fetch`, `build` (scip-java), `fill`, `upload` and `fail` (reporting an
   outcome). The claim is asked outside any span, because most claims find nothing and a
   trace per poll would bury the jobs; once one is claimed, the job's span and its `claim`
   child are started back at the moment it was asked for. Every GraphQL request the
   indexer sends carries the current span as a W3C `traceparent`, which the API's request
   span joins (2.), so the `createArtifactIndexUpload` and `finalizeArtifactIndexUpload`
   requests are children of the job's `upload` span. The presigned PUT carries none: object storage has no part in the trace.
   Its lines carry `claim_id`, `artifact` and `attempt`, and the line saying a job was
   uploaded also carries the ingest job's `job_id`, so one query finds both roles' lines
   about it. `horizon.artifact.job.duration` (by outcome) and
   `horizon.artifact.build.duration` (scip-java alone, by how it ended) are recorded.
5. **Telemetry is otel4s, wired to the OpenTelemetry Java SDK only when asked for.**
   `Telemetry(tracer, meter)` is built once per role and handed to Skunk (`Sessions.pooled`),
   so a statement's span is a child of its request's or job's. With
   `HORIZON_OTEL_ENABLED=true` it comes from the SDK's autoconfiguration, driven by the
   standard `OTEL_*` variables, exporting OTLP over `http/protobuf` through the JDK's HTTP
   client. Otherwise it is otel4s's no-op. It is off by default because the SDK would
   otherwise export to `localhost:4318` and log a failure every few seconds wherever no
   collector listens. A deployment that wants something else starts a role through
   `horizon.api.Main.serveWith` or `horizon.ingest.Main.runWith` with its own `Telemetry`.
   The roles are named `horizon-api`, `horizon-worker` and `horizon-indexer`.
6. **Logs stay on stderr, not OTel.** `HORIZON_LOG_FORMAT=json` writes them as JSON lines
   with the MDC as an object, and `text` (the default) prints it in braces after the
   logger. `trace_id` and `span_id` in a line's MDC join it to its trace.

## Consequences

- Every line written while a request or job runs names it, including lines from code that
  knows nothing about requests or jobs, as long as it logs through `Log`. A raw SLF4J
  logger writes none of these fields. Anything new that logs from `IO` should take a `Log`
  built on the role's `LogContext`; on the API's `Task` side, `Log.instance[Task]` over
  `ZIO.logAnnotations`.
- `Bridge.task` takes a `Bridge.Runner` (dispatcher, log context, tracer) where it took a
  `Dispatcher`. Bridged `IO` that did not come from a request, such as a test's, runs with
  no fields.
- The OTLP exporter goes over the JDK sender, not the SDK's default OkHttp one, so the
  image carries no OkHttp, Okio or Kotlin standard library. The JDK sender speaks only
  HTTP: `OTEL_EXPORTER_OTLP_PROTOCOL=grpc` fails the start. `TelemetrySuite` starts the
  SDK from the build's classpath, so a sender dropped from the build fails a test, not a
  deployment.
- A request's span ends when its response is returned, before ember streams the body.
- Request lines do not name the GraphQL operation: that would mean reading the body in
  middleware. The span is where to add it.
- The indexer's claim request is the one the API sees without a `traceparent`, so an
  idle indexer's polls are traces of the API's alone. The ingest job a finished upload
  queues is its own root span in the worker, not a child of the indexer's: what joins the
  two is the ingest job's id, on the indexer's summary line and as the
  `horizon.artifact.ingest_job_id` attribute of its span.
- The indexer's progress lines, which went to stdout through `Console`, go to stderr
  through `Log` like the other roles'. Only its startup line stays on the console.
