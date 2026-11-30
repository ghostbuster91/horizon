# 0016: Verified TLS to Postgres, and bucket provisioning that is optional and non-destructive

- **Status**: Accepted
- **Date**: 2026-11-30

## Context

Horizon was built and tested against a local Postgres and Garage. Two things stood in the
way of a managed cloud deployment such as RDS and S3:

- **Postgres connections were plain TCP.** Skunk was never given an `SSL` setting, so it
  never asked for TLS. RDS for PostgreSQL 15 and later refuses unencrypted connections by
  default (`rds.force_ssl`). The JDBC driver Flyway uses negotiates TLS on its own, so
  migrations would have passed and then the api and worker pools would have been refused.
- **The worker provisioned the bucket on every boot, and could not be told not to.** Its
  `CreateBucket` named no region, which AWS refuses outside `us-east-1`. Its lifecycle
  `put` replaced the bucket's whole configuration, deleting any rule an operator had added.
  And it needed bucket-level IAM permissions that a bucket managed by Terraform should not
  have to grant.

## Decision

1. **`DbTls` is `VerifyFull(rootCert)` or `Disabled`, and defaults to `VerifyFull`.**
   `HORIZON_DB_SSL_MODE` is `verify-full` or `disable`; `HORIZON_DB_SSL_ROOT_CERT` is an
   optional PEM file of authorities (the RDS bundle), without which the JVM's trust store
   is used. There is no `require`-style "encrypted but unverified" mode: it stops a passive
   listener only. Verifying the chain without the hostname is not offered either, since a
   cloud provider's authority signs every customer's database. TLS is the default because
   a deployment that forgets to set it should fail, not connect in the clear, as with
   `Secure` cookies (`HORIZON_INSECURE_COOKIES`).
2. **Skunk and JDBC get the same setting.** `DbConfig.jdbcUrl` turns it into pgjdbc's
   `sslmode=verify-full`, with `sslrootcert` or, without one, `DefaultJavaSSLFactory`, so
   that both use the same authorities.
3. **The hostname is bound into the TLS engine by Horizon.** fs2 creates its `SSLEngine`
   without the peer's host, so JSSE has no name to check the certificate against.
   `DbTlsContext` wraps the `SSLContext` so that every engine is created for the configured
   host and port, and turns on the `HTTPS` endpoint identification algorithm. JSSE then
   does the standard check, for DNS names and IP addresses alike.
4. **Tested against a real TLS-only server.** The db tests boot a second Postgres
   cluster that accepts TLS only, with a certificate for `localhost` from a throwaway
   authority made by `openssl` (now in the devShell). They check the right authority
   connects, and that a wrong hostname, an untrusted authority or no TLS are all refused,
   through both Skunk and JDBC.
5. **Provisioning is optional and keeps what it did not write.**
   `HORIZON_S3_PROVISION_BUCKET=false` skips it. When it runs, `CreateBucket` names the
   region (except `us-east-1`, which AWS refuses by name). The lifecycle rule is merged:
   the existing rules are read back, an earlier version of Horizon's rule (by id) is
   dropped, and the rest are kept.

## Consequences

- A local Postgres without TLS needs `HORIZON_DB_SSL_MODE=disable`, as the README's
  development section now says.
- On RDS, `HORIZON_DB_HOST` must be the name the certificate carries (the instance or
  cluster endpoint). An IP address, or a CNAME of your own, fails the hostname check.
- An operator who turns provisioning off owns the raw-upload expiry rule
  (`uploads/expiring/`, `HORIZON_S3_RAW_UPLOAD_RETENTION_DAYS`).
- Two `Buckets.provision` calls racing on a bucket's lifecycle configuration can still
  lose an operator rule written between one's read and its put. Provisioning runs once at
  worker startup, so that window is small.
- S3 credentials come from the SDK's default chain, which covers the deployment this was
  written for (an EC2 instance profile) and ECS task roles. EKS with IAM roles for service
  accounts would also need the SDK's `sts` module on the classpath: without it, the chain
  skips the web identity token silently and finds no credentials.
- The AWS path itself (RDS, S3, IAM roles) is covered only by these local stand-ins. The
  first real deployment is its test.
