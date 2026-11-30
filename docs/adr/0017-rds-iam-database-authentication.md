# 0017: RDS IAM authentication, with a password made per connection

- **Status**: Accepted
- **Date**: 2026-11-30

## Context

Horizon runs on an EC2 instance whose instance profile already gives it S3 access (ADR
0016). Its database password was the one long-lived credential left that had to be
stored, injected and rotated somewhere, all for a database on RDS that can instead
authenticate the instance's own IAM role.

An RDS IAM token is a SigV4-presigned `connect` request for one host, port, user and
region, signed with the role's credentials and valid for 15 minutes. It is presented as
the password, over TLS only. A connection only needs it to be valid when it opens; an open
connection outlives it. But a pool opens connections for as long as the process runs, so a
token made once at startup stops working 15 minutes later.

## Decision

1. **`DbAuth` replaces the optional password**: `Trust` (no password, the test clusters),
   `Password(value)`, or `Iam(region)`. `HORIZON_DB_AUTH` is `password` (the default) or
   `iam`, with `HORIZON_DB_IAM_REGION`. IAM with TLS off, a password with IAM, and a region
   without IAM are configuration errors.
2. **Passwords are asked for once per new connection** (`DbPasswords[F]`). Skunk's
   `Session.Builder.withCredentials` takes an effect that it runs for every connection it
   opens, which is exactly that. For `Iam`, each run signs a fresh token with the SDK's
   `RdsUtilities`, locally and without a network call, over the default credentials chain
   (the instance profile), which caches and refreshes the role's credentials itself.
3. **Flyway gets one token per run**, made just before it. Its connections are opened by
   JDBC, which has no per-connection hook short of running an effect from inside a JDBC
   callback. A migration run at startup opens its connections well within 15 minutes.
4. **The `rds` SDK module is a dependency of `db`**, for `RdsUtilities` alone. Its
   transitive dependencies are the ones `s3` already brings.
5. **Tested where it can be.** RDS cannot be run locally, so the tests check what can be
   checked without it: a token is a presigned `connect` request for the right host, user,
   region, service (`rds-db`) and 15-minute expiry; a password reaches a real Postgres
   that checks it (SCRAM, over TLS), through both Skunk and JDBC; a wrong one is refused;
   and a new connection asks for a password while a reused one does not.

## Consequences

- A deployment with IAM authentication has no database password anywhere: not in the
  environment, not in a secrets manager.
- On the AWS side: IAM authentication turned on for the database, the user granted
  `rds_iam`, and the instance role allowed `rds-db:connect` on that user (README, "On AWS").
- A migration that ran for longer than 15 minutes and opened a new connection after that
  would fail. Nothing in the schema's history comes close.
- The first real deployment is the test of the RDS side itself: the token format comes
  from the SDK, and whether RDS accepts it is not something these tests can show.
