package horizon.db

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path

import scala.concurrent.duration.*

import cats.syntax.all.*
import ciris.*

/** How the connection to Postgres is protected.
  *
  * Two settings, not libpq's six. Encrypting without checking the certificate stops a
  * passive listener but not anyone in the path, so it is left out. Verifying the chain
  * without the hostname accepts any certificate the authority ever issued, which for a
  * cloud provider's CA is every customer's database.
  */
enum DbTls {

  /** Plain TCP: a database on the same host or a private network the operator trusts. */
  case Disabled

  /** TLS, with the server's certificate chain and hostname both verified.
    *
    * `rootCert` is a PEM file of the authorities to trust, which may hold several
    * certificates (AWS publishes one bundle for every RDS region). Without one, the JVM's
    * default trust store is used, which honors `-Djavax.net.ssl.trustStore`.
    */
  case VerifyFull(rootCert: Option[Path])
}

/** How Horizon proves who it is to Postgres. */
enum DbAuth {

  /** No password: `trust` authentication, which is how the test clusters run. */
  case Trust

  /** A fixed password, read once at startup. */
  case Password(value: String)

  /** RDS IAM authentication: each new connection presents a token signed with the AWS
    * credentials of the instance Horizon runs on, so no database password exists anywhere.
    * A token is valid for 15 minutes, which is why it is made per connection (see
    * [[DbPasswords]]). `region` is the database's, which the signature covers.
    */
  case Iam(region: String)
}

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
    auth: DbAuth,
    tls: DbTls,
    /** Size of the session pool.
      *
      * Ingest is one session per job doing long transactions; the API is many short
      * queries. They are the same binary in two roles (spec §4), so the roles configure
      * this differently rather than sharing a number.
      */
    maxSessions: Int = 10,
    /** How long a request may go unanswered before its connection is failed
      * ([[ReplyDeadlineSocket]]). It never applies to an idle connection.
      *
      * It bounds a request written to a Postgres that vanished without closing the
      * connection (a failover, a dropped NAT entry), which would otherwise wait as long as
      * the kernel retransmits, about 15 minutes. A statement that legitimately runs longer
      * fails, which is why the worker, whose statements are longer, sets more.
      */
    readTimeout: FiniteDuration = 60.seconds
) {

  /** The same [[tls]] as Skunk gets, in pgjdbc's terms. Without a root certificate,
    * pgjdbc's own default would read `~/.postgresql/root.crt`; `DefaultJavaSSLFactory`
    * makes it use the JVM's trust store, as Skunk does.
    *
    * The same [[Keepalive]] too, through [[KeepaliveSocketFactory]]. Not [[readTimeout]],
    * though pgjdbc's `socketTimeout` would be just that: this URL is for migrations, whose
    * statements may run as long as the table they change is big.
    */
  def jdbcUrl: String = {
    val parameters = tls match {
      case DbTls.Disabled               => "sslmode=disable"
      case DbTls.VerifyFull(Some(cert)) =>
        s"sslmode=verify-full&sslrootcert=${URLEncoder.encode(cert.toString, StandardCharsets.UTF_8)}"
      case DbTls.VerifyFull(None) =>
        "sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory"
    }
    val keepalive = s"tcpKeepAlive=true&socketFactory=${classOf[KeepaliveSocketFactory].getName}"
    s"jdbc:postgresql://$host:$port/$database?$parameters&$keepalive"
  }
}

object DbConfig {

  /** The `HORIZON_DB_*` variables every role that reaches Postgres reads.
    *
    * TLS is on unless switched off: `HORIZON_DB_SSL_MODE` is `verify-full` (the default) or
    * `disable`, and `HORIZON_DB_SSL_ROOT_CERT` names a PEM file of authorities to trust.
    *
    * `HORIZON_DB_AUTH` is `password` (the default: `HORIZON_DB_PASSWORD`, or none) or `iam`
    * (RDS IAM authentication, in `HORIZON_DB_IAM_REGION`). IAM authentication needs TLS,
    * since RDS refuses it without, and a token is a credential.
    *
    * A setting that would be ignored is refused instead (a root certificate with TLS off, a
    * password with IAM authentication), because whoever set it expected it to be used.
    */
  def fromEnv(
      defaultMaxSessions: Int,
      defaultReadTimeout: FiniteDuration = 60.seconds
  ): ConfigValue[Effect, DbConfig] =
    (
      env("HORIZON_DB_HOST").default("localhost"),
      env("HORIZON_DB_PORT").as[Int].default(5432),
      env("HORIZON_DB_NAME").default("horizon"),
      env("HORIZON_DB_USER").default("horizon"),
      authFromEnv,
      tlsFromEnv,
      env("HORIZON_DB_MAX_SESSIONS").as[Int].default(defaultMaxSessions),
      env("HORIZON_DB_READ_TIMEOUT").as[FiniteDuration].default(defaultReadTimeout)
    ).parTupled.flatMap { case (host, port, database, user, auth, tls, maxSessions, readTimeout) =>
      (auth, tls) match {
        case (DbAuth.Iam(_), DbTls.Disabled) =>
          ConfigValue.failed(
            ConfigError(
              "HORIZON_DB_AUTH is iam, which needs TLS, but HORIZON_DB_SSL_MODE is disable"
            )
          )
        case _ if maxSessions <= 0 =>
          ConfigValue.failed(
            ConfigError(s"HORIZON_DB_MAX_SESSIONS must be > 0, got $maxSessions")
          )
        case _ if readTimeout <= Duration.Zero =>
          ConfigValue.failed(
            ConfigError(s"HORIZON_DB_READ_TIMEOUT must be > 0, got $readTimeout")
          )
        case _ =>
          ConfigValue.default(
            DbConfig(host, port, database, user, auth, tls, maxSessions, readTimeout)
          )
      }
    }

  private def authFromEnv: ConfigValue[Effect, DbAuth] =
    (
      env("HORIZON_DB_AUTH").default("password"),
      // `.secret` redacts the password from any error ciris reports while loading it.
      env("HORIZON_DB_PASSWORD").secret.option.map(_.map(_.value)),
      env("HORIZON_DB_IAM_REGION").option
    ).parTupled.flatMap {
      case ("password", password, None) =>
        ConfigValue.default(password.fold(DbAuth.Trust)(DbAuth.Password(_)))
      case ("password", _, Some(_)) =>
        ConfigValue.failed(
          ConfigError("HORIZON_DB_IAM_REGION is set, but HORIZON_DB_AUTH is password")
        )
      case ("iam", None, Some(region)) => ConfigValue.default(DbAuth.Iam(region))
      case ("iam", None, None)         =>
        ConfigValue.failed(
          ConfigError("HORIZON_DB_AUTH is iam, so HORIZON_DB_IAM_REGION must be set")
        )
      case ("iam", Some(_), _) =>
        ConfigValue.failed(ConfigError("HORIZON_DB_PASSWORD is set, but HORIZON_DB_AUTH is iam"))
      case (other, _, _) =>
        ConfigValue.failed(ConfigError(s"HORIZON_DB_AUTH must be password or iam, got $other"))
    }

  private def tlsFromEnv: ConfigValue[Effect, DbTls] =
    (
      env("HORIZON_DB_SSL_MODE").default("verify-full"),
      env("HORIZON_DB_SSL_ROOT_CERT").map(Path.of(_)).option
    ).parTupled.flatMap {
      case ("verify-full", rootCert) => ConfigValue.default(DbTls.VerifyFull(rootCert))
      case ("disable", None)         => ConfigValue.default(DbTls.Disabled)
      case ("disable", Some(_))      =>
        ConfigValue.failed(
          ConfigError("HORIZON_DB_SSL_ROOT_CERT is set, but HORIZON_DB_SSL_MODE is disable")
        )
      case (other, _) =>
        ConfigValue.failed(
          ConfigError(s"HORIZON_DB_SSL_MODE must be verify-full or disable, got $other")
        )
    }
}
