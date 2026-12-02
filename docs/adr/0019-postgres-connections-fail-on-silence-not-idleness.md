# 0019: Postgres connections fail on an unanswered request, never on idleness

- **Status**: Accepted

## Context

A Postgres that vanishes without closing its connections (an RDS failover, a dropped NAT
or connection-tracking entry) sends no FIN or RST. Unless the client notices otherwise,
a session waits on it for as long as the kernel allows. Both halves of the pool hang on
that wait: a request, and Skunk's uncancelable reset (`UNLISTEN *`, `RESET ALL`) of a
session given back to the pool. That reset holds SIGTERM up too.

Skunk's `readTimeout` was the bound, and it was wrong for a pool. Skunk reads every
connection continuously on a background fiber, so the timeout applies to every read,
including the one an idle session sits in. A pooled session unused for 60 seconds was
failed by its own reader, and the next request to borrow it failed at once.

TCP keepalive replaces it for idle connections, but not entirely. Linux sends no keepalive
probes while written data is unacknowledged. It retransmits instead, for about 15 minutes
(`tcp_retries2`), and `TCP_USER_TIMEOUT`, which shortens that, is not a socket option the
JDK can set. A request written to a peer that has already gone therefore waits about 15
minutes. That is longer than the worker's 15-minute lease (ADR 0004).

## Decision

1. **Sessions are assembled from Skunk's own parts** (`Protocol`, `Session.fromProtocol`,
   `Pool`, `Recyclers.full`), not by `Session.Builder`. The builder opens its sockets
   itself, through fs2's `Network`, which is sealed, so there is no other way to give a
   connection a socket of Horizon's own.
2. **Every connection's socket is a `ReplyDeadlineSocket`**: the clock starts at a write
   and stops at the next byte read, and the socket fails if it runs out. This is the bound
   Skunk's `readTimeout` was meant to be, and it never runs on an idle connection.
   `HORIZON_DB_READ_TIMEOUT` sets it: `60s`, or `5m` for the worker, whose statements run
   longer. Its scope is TCP, beneath TLS, so the handshake and startup are covered too;
   the TCP connect itself is bounded by the same duration so dropped SYNs fail on schedule
   instead of waiting for `tcp_syn_retries`. Once failed, the socket fails fast on any
   further read or write rather than touching the dead underlying connection during close.
3. **Keepalive is tuned on every socket**, Skunk's and pgjdbc's: a probe after 60 seconds
   of silence, then every 10 seconds, failing after six. It catches a vanished peer while
   nothing is in flight, including a long statement whose request the server received.
   pgjdbc gets it through `KeepaliveSocketFactory`, named in `DbConfig.jdbcUrl`. The timing
   options are set only where the platform supports them (not on Windows before JDK 22).
4. **A failed connection is never handed out.** Skunk's pool checks a session only when it
   comes back, so `Sessions` checks again on borrow and replaces one whose socket has
   already failed. That costs no round trip, since the reader has already seen the failure.
   The pool's reset is skipped for a failed connection, which is closed instead.
5. **Migrations get keepalive but not the deadline.** pgjdbc's `socketTimeout` would be the
   same bound, but a migration's statement may run as long as the table it changes is big.

## Consequences

- A request to a vanished Postgres fails after `HORIZON_DB_READ_TIMEOUT`, and so does a new
  connection to it. A connection that dies while idle in the pool is replaced without the
  next borrower seeing an error.
- A statement that legitimately runs longer than `HORIZON_DB_READ_TIMEOUT` fails as if the
  database were gone, as it did with Skunk's `readTimeout`. Anything that needs longer
  needs a larger setting for its role, not a separate path.
- `Sessions` depends on Skunk's lower-level API, which is public but changes more often
  between releases than `Session.Builder` does. A Skunk upgrade should check that
  `Sessions.connection` still matches what `Session.Builder` does in that version
  (`Builder.pooledExplicitTracer`, `Builder.sessions`, `Builder.fromSockets`).
- Any byte read counts as the answer, because the socket cannot tell which bytes answer
  which request. That holds because Skunk sends one request at a time and only after
  reading the previous reply.
- A migration written to a vanished peer still waits for the kernel's retransmission
  limit. It ends after about 15 minutes, no longer never.
- Separately, a worker's transitions on its own job are now conditional on its claim (ADR
  0004's `updateProgress`, `markReady`, `markFailed`, `release`). The worker's longest
  database wait is now under its lease, but a reaped job can still be reclaimed while its
  first worker is alive and stalled, on S3 for example. That worker can no longer
  overwrite the job's new owner, and aborts on the next `updateProgress` heartbeat once
  Postgres reports the claim is gone.
