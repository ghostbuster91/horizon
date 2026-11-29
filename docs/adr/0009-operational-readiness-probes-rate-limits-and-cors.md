# 0009: Operational readiness — health probes, ad-hoc rate limiting, CORS, and SLF4J logging

- **Status**: Accepted
- **Date**: 2026-11-26

## Context

Horizon's API and worker binaries were previously missing four production essentials called out in `docs/spec.md` §6 and standard container/orchestrator deployments:
1. Unauthenticated liveness and readiness probes for Kubernetes/load balancers.
2. Per-user rate limiting on ad-hoc GraphQL queries (`spec §6`: *"persisted queries for the frontend; ad-hoc queries only for authenticated humans, at a lower rate limit"*).
3. Configurable CORS support and opt-in non-HTTPS cookie handling for browser frontends and local development.
4. A real SLF4J logging backend (processes previously fell back to SLF4J NOP and `Console[IO].errorln`).

## Decision

1. **Health & readiness probes (`HealthRoutes`)**:
   - `GET /healthz` returns `200 OK` without touching Postgres (process liveness).
   - `GET /readyz` executes `SELECT 1` on the Skunk pool with a 2-second timeout, returning `200 OK` when healthy and `503 Service Unavailable` otherwise.
2. **Per-user ad-hoc rate limiter (`AdHocRateLimiter`)**:
   - In-memory token bucket keyed by `UserId` (`Ref[IO, Map[UserId, Bucket]]` + `Clock[IO].monotonic`), with idle-entry eviction to keep memory bounded.
   - Configured via `HORIZON_ADHOC_RATE_LIMIT_PER_MINUTE` (default 60) and `HORIZON_ADHOC_RATE_LIMIT_BURST` (default 20).
   - Enforced inside `GraphQLApi.adHocGate` exclusively for authenticated human ad-hoc queries; pre-registered persisted queries and CI control-plane operations are unaffected.
3. **CORS & local HTTP cookies (`CorsPolicy`, `LoginRoutes`, `ApiConfig`)**:
   - `HORIZON_CORS_ALLOWED_ORIGINS` (optional comma-separated list of strict `scheme://host[:port]` origins) enables credentialed CORS via http4s `CORS.policy`. Unset/empty stays fail-closed with no CORS headers.
   - `HORIZON_INSECURE_COOKIES` (default `false`) permits omitting the `Secure` attribute on session/state cookies for local `http://localhost` development without weakening production defaults.
4. **Structured SLF4J / Logback logging**:
   - Bundle `ch.qos.logback:logback-classic` with a single shared `logback.xml` (respecting `HORIZON_LOG_LEVEL`, default `INFO`, logging to `stderr`) and emit operational lifecycle logs from `api.Main`, `ingest.Main`, and `IngestWorkerLoop`.

## Consequences

- Orchestrators can probe `/healthz` and `/readyz` independently without OAuth cookies or triggering GraphQL validation.
- Ad-hoc rate limiting is per-process in memory; if Horizon scales out horizontally behind a load balancer, each replica enforces the configured per-user limit locally (acceptable until a shared store is demonstrably needed).
- `HORIZON_INSECURE_COOKIES` must remain `false` in any production deployment behind TLS.
