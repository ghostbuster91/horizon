package horizon.db

import java.net.ServerSocket
import java.nio.file.{Files, Path}
import java.sql.{Connection, SQLException}
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

import scala.jdk.CollectionConverters.*
import scala.util.Using

import org.postgresql.ds.PGSimpleDataSource

/** A throwaway Postgres cluster for the schema tests.
  *
  * The schema is the thing under test, so there is nothing useful to mock: every property
  * these tests assert — a unique index over `lower(…)`, hash partition routing, what a
  * cascade reaches, what a view computes — is behaviour of a real server or it is nothing.
  * So the harness runs `initdb` and `pg_ctl` against a temporary directory and throws the
  * cluster away afterwards.
  *
  * The binaries come from the nix devShell (`flake.nix` pins Postgres 16, the minimum spec
  * §3 commits to). Their absence is a **failure**, not a skipped test: a schema suite that
  * silently passes because it never ran is worse than no suite at all.
  *
  * One cluster per JVM, one database per suite. Durability is off throughout — this data
  * exists for milliseconds, and a crash means re-running the tests.
  *
  * Lifetime is why `modules/db` forks its test JVM (see build.sbt). The sbt server is a
  * long-lived JVM, so without forking the shutdown hook below never runs and every
  * `sbt test` leaves a database server behind.
  */
object TestPostgres {

  /** A database owned by the calling suite.
    *
    * Connections come from the driver's own [[DataSource]] rather than `DriverManager`.
    * Under sbt's layered test classloaders `DriverManager`'s service lookup only finds the
    * driver once something else has loaded it, so a suite that connected from its
    * constructor failed while one that connected inside a test body passed — purely on
    * ordering. A [[DataSource]] has no such dependence on load order.
    */
  final class Database(
      val config: DbConfig,
      val user: String,
      val password: String,
      val dataSource: DataSource
  ) {

    /** For Flyway, which is JDBC. Runtime queries go through [[config]] and Skunk. */
    def jdbcUrl: String = config.jdbcUrl

    def connection(): Connection = dataSource.getConnection()

    def withConnection[A](use: Connection => A): A = Using.resource(connection())(use)
  }

  /** Creates a fresh database and applies every migration to it.
    *
    * `name` ends up in the database name, so a failure can be traced to the suite that
    * produced it.
    */
  def migrated(name: String, collation: Collation = Collation.Bytes): Database = {
    val database = create(name, collation)
    val summary  = Migrations.run(database.jdbcUrl, database.user, database.password)
    require(summary.applied > 0, s"no migrations were applied to $name")
    database
  }

  /** How a database orders text that names no collation of its own. */
  enum Collation(val createOptions: String) {

    /** The cluster's own, `C`: by bytes. What every suite gets unless it asks, so that a
      * test asserting an `ORDER BY` reads the same on every machine.
      */
    case Bytes extends Collation("")

    /** A language's order, with punctuation ignored at the first level: what glibc's
      * `en_US.UTF-8` does, which is the collation of an RDS database nobody chose one
      * for. For whatever has to hold in production and would hold in `C` by accident: an
      * order the application computes and the database checks.
      *
      * Through ICU, which the server carries, rather than the host's `en_US.UTF-8`, which
      * a machine may not have. `ka-shifted` is the ignoring of punctuation.
      */
    case Linguistic
        extends Collation("TEMPLATE template0 LOCALE_PROVIDER icu ICU_LOCALE 'en-US-u-ka-shifted'")
  }

  /** Creates a fresh, empty database — for tests of migration itself. */
  def create(name: String, collation: Collation = Collation.Bytes): Database = {
    val database = s"${name.toLowerCase}_${counter.incrementAndGet()}"
    cluster.withAdminConnection { connection =>
      Using.resource(connection.createStatement()) { statement =>
        val _ = statement.execute(s"CREATE DATABASE $database ${collation.createOptions}")
      }
    }
    Database(
      DbConfig(
        host = "127.0.0.1",
        port = cluster.port,
        database = database,
        user = Cluster.Role,
        // The cluster runs with `trust` authentication, so there is no password to send.
        auth = DbAuth.Trust,
        tls = DbTls.Disabled,
        maxSessions = 4
      ),
      Cluster.Role,
      "",
      Cluster.dataSource(cluster.port, database)
    )
  }

  private val counter = AtomicInteger(0)

  /** A server that accepts TLS connections only, the way RDS does by default, with a
    * certificate for `localhost` and nothing else, signed by a throwaway authority.
    */
  final class TlsServer(val port: Int, val database: String, val rootCert: Path) {

    def config(host: String, tls: DbTls): DbConfig =
      DbConfig(host, port, database, Cluster.Role, DbAuth.Trust, tls, maxSessions = 2)

    /** As [[TlsServer.PasswordUser]], which the server checks a password for, unlike the
      * `trust` superuser above. RDS IAM authentication reaches Postgres the same way: the
      * token is the password.
      */
    def withPassword(auth: DbAuth): DbConfig =
      DbConfig(
        "localhost",
        port,
        database,
        TlsServer.PasswordUser,
        auth,
        DbTls.VerifyFull(Some(rootCert)),
        maxSessions = 2
      )
  }

  object TlsServer {
    val PasswordUser: String = "horizon_password"
    val Password: String     = "correct-horse"
  }

  /** One per JVM, like the plain cluster; a fresh database on it per call. */
  def tlsOnly(name: String): TlsServer = {
    val database = s"${name.toLowerCase}_${counter.incrementAndGet()}"
    val server   = tlsCluster
    Using.resource(server.cluster.adminDataSource(tls = true).getConnection()) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        val _ = statement.execute(s"CREATE DATABASE $database")
      }
    }
    TlsServer(server.cluster.port, database, server.rootCert)
  }

  private lazy val cluster: Cluster = {
    quietFlyway()
    Cluster.start(_ => ("", ()))._1
  }

  private final class StartedTls(val cluster: Cluster, val rootCert: Path)

  private lazy val tlsCluster: StartedTls = {
    quietFlyway()
    val (started, rootCert) = Cluster.start { instanceDir =>
      // Absolute: the server resolves relative paths against its data directory.
      val files = Certificates.issue(instanceDir.toAbsolutePath.resolve("tls"))
      val hba   = instanceDir.toAbsolutePath.resolve("pg_hba.conf")
      val _     = Files.writeString(
        hba,
        s"""hostssl   all ${TlsServer.PasswordUser} 127.0.0.1/32 scram-sha-256
          |hostssl   all all 127.0.0.1/32 trust
          |hostssl   all all ::1/128      trust
          |hostnossl all all 0.0.0.0/0    reject
          |hostnossl all all ::/0         reject
          |""".stripMargin
      )
      (
        s"-c ssl=on -c ssl_cert_file=${files.serverCert} -c ssl_key_file=${files.serverKey} " +
          s"-c hba_file=$hba",
        files.rootCert
      )
    }
    Using.resource(started.adminDataSource(tls = true).getConnection()) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        // A superuser, so that migrations run as it too; what is under test is how it signs in.
        val _ = statement.execute(
          s"CREATE ROLE ${TlsServer.PasswordUser} SUPERUSER LOGIN PASSWORD '${TlsServer.Password}'"
        )
      }
    }
    StartedTls(started, rootCert)
  }

  /** Flyway logs a dozen INFO lines per migration through JUL, once per database, which
    * buries the actual test failures. Warnings still come through.
    */
  private def quietFlyway(): Unit =
    java.util.logging.Logger.getLogger("org.flywaydb").setLevel(java.util.logging.Level.WARNING)
}

/** A certificate authority and a server certificate for `localhost` signed by it, made
  * with `openssl` from the devShell.
  */
private object Certificates {

  final case class Files(rootCert: Path, serverCert: Path, serverKey: Path)

  def issue(directory: Path): Files = {
    val dir        = java.nio.file.Files.createDirectories(directory)
    val openssl    = Cluster.binary("openssl")
    val caKey      = dir.resolve("ca.key")
    val caCert     = dir.resolve("ca.crt")
    val serverKey  = dir.resolve("server.key")
    val serverCsr  = dir.resolve("server.csr")
    val serverCert = dir.resolve("server.crt")
    val extensions = dir.resolve("server.ext")
    Cluster.execute(
      Seq(openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1") ++
        Seq("-subj", "/CN=Horizon test CA", "-keyout", caKey.toString, "-out", caCert.toString) ++
        Seq("-addext", "basicConstraints=critical,CA:TRUE") ++
        Seq("-addext", "keyUsage=critical,keyCertSign,cRLSign")
    )
    Cluster.execute(
      Seq(openssl, "req", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=localhost") ++
        Seq("-keyout", serverKey.toString, "-out", serverCsr.toString)
    )
    // `localhost` only, so that connecting to 127.0.0.1 is a hostname mismatch.
    val _ = java.nio.file.Files.writeString(
      extensions,
      "subjectAltName=DNS:localhost\nextendedKeyUsage=serverAuth\n"
    )
    Cluster.execute(
      Seq(openssl, "x509", "-req", "-days", "1", "-in", serverCsr.toString) ++
        Seq("-CA", caCert.toString, "-CAkey", caKey.toString, "-CAcreateserial") ++
        Seq("-extfile", extensions.toString, "-out", serverCert.toString)
    )
    // Postgres refuses a key anyone but its owner can read.
    val _ = java.nio.file.Files.setPosixFilePermissions(
      serverKey,
      java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
    )
    Files(caCert, serverCert, serverKey)
  }
}

private final class Cluster(instanceDir: Path, val port: Int) {

  def withAdminConnection[A](use: Connection => A): A =
    Using.resource(Cluster.dataSource(port, "postgres").getConnection())(use)

  /** For the TLS-only cluster, which refuses the plain connection above. Encrypted but
    * unverified: this is the harness creating databases, not the thing under test.
    */
  def adminDataSource(tls: Boolean): DataSource = {
    val source = Cluster.dataSource(port, "postgres").asInstanceOf[PGSimpleDataSource]
    if tls then source.setSslMode("require")
    source
  }

  def stop(): Unit = {
    // `immediate` rather than a clean shutdown: there is nothing here worth flushing, and
    // a test run should not wait on a checkpoint.
    Cluster.quietly(Cluster.stopCommand(instanceDir))
    Cluster.deleteRecursively(instanceDir)
  }
}

private object Cluster {

  /** The cluster superuser. Not `postgres`, so that a misconfigured test cannot reach a
    * real local cluster by accident.
    */
  val Role = "horizon_test"

  /** Holds the pid of the JVM that started a cluster, so a later run can tell an abandoned
    * instance from one a parallel run is still using.
    */
  private val OwnerMarker = "owner.pid"

  def dataSource(port: Int, database: String): DataSource = {
    val source = PGSimpleDataSource()
    source.setServerNames(Array("127.0.0.1"))
    source.setPortNumbers(Array(port))
    source.setDatabaseName(database)
    source.setUser(Role)
    source
  }

  /** `configure` may write files into the instance directory, and returns extra server
    * options that refer to them, along with anything the caller needs back about them.
    */
  def start[A](configure: Path => (String, A)): (Cluster, A) = {
    val root = targetDirectory()
    sweepAbandoned(root)

    val instanceDir = claimInstanceDirectory(root)
    val dataDir     = instanceDir.resolve("data")
    val log         = instanceDir.resolve("server.log")
    val port        = freePort()

    val (extraOptions, configured) = configure(instanceDir)

    execute(
      Seq(
        binary("initdb"),
        "-D",
        dataDir.toString,
        "-U",
        Role,
        "--auth=trust",
        // Everything here is thrown away; fsyncing it during initdb is pure latency.
        "--no-sync",
        "--encoding=UTF8",
        // C collation keeps text ordering deterministic across machines, so a test that
        // asserts an ORDER BY cannot pass on one developer's laptop and fail on another's.
        "--locale=C"
      )
    )

    try
      execute(
        Seq(
          binary("pg_ctl"),
          "-D",
          dataDir.toString,
          "-l",
          log.toString,
          "-o",
          s"-p $port -h 127.0.0.1 -c listen_addresses=127.0.0.1 " +
            // TCP only. Two reasons, both found the hard way: a nixpkgs server defaults
            // its socket directory to /run/postgresql, which does not exist for an
            // unprivileged user, and a unix socket path is capped at ~107 bytes, so one
            // under a deep checkout path fails on someone else's machine and not on
            // yours. JDBC speaks TCP regardless.
            "-c unix_socket_directories= " +
            "-c fsync=off -c full_page_writes=off -c synchronous_commit=off " +
            extraOptions,
          // Wait for the server to accept connections, so the first test does not race it.
          "-w",
          "start"
        )
      )
    catch {
      case failure: IllegalStateException =>
        // pg_ctl says "Examine the log output" and then does not show it, which is no help
        // at all in CI where the directory is gone by the time anyone looks.
        val detail = if Files.exists(log) then Files.readString(log) else "(no server log)"
        throw IllegalStateException(s"${failure.getMessage}\n--- server log ---\n$detail", failure)
    }

    val cluster = Cluster(instanceDir, port)
    Runtime.getRuntime.addShutdownHook(Thread(() => cluster.stop()))
    (cluster, configured)
  }

  def stopCommand(instanceDir: Path): Seq[String] =
    Seq(binary("pg_ctl"), "-D", instanceDir.resolve("data").toString, "-m", "immediate", "stop")

  /** A new instance directory, already carrying its owner marker when it appears.
    *
    * sbt forks a JVM per suite and runs them in parallel, and each sweeps on startup. A
    * directory created first and marked after would, in between (or while the marker is
    * half written), look abandoned to another JVM's sweep, which deletes it. So it is
    * prepared under a name the sweep ignores and renamed into place in one atomic step.
    */
  private def claimInstanceDirectory(root: Path): Path = {
    val staging = Files.createTempDirectory(root, StagingPrefix)
    val _       =
      Files.writeString(staging.resolve(OwnerMarker), ProcessHandle.current().pid().toString)
    Files.move(
      staging,
      root.resolve(InstancePrefix + staging.getFileName.toString.stripPrefix(StagingPrefix)),
      java.nio.file.StandardCopyOption.ATOMIC_MOVE
    )
  }

  private val InstancePrefix = "postgres-"
  private val StagingPrefix  = "staging-"

  /** Stops and removes instances whose owning JVM is gone.
    *
    * `pg_ctl start` daemonizes, so a hard-killed test JVM leaves a server running with
    * nobody to stop it. The owner pid is what distinguishes that from a cluster a parallel
    * `sbt test` is still using, which must be left alone.
    */
  private def sweepAbandoned(root: Path): Unit =
    Using.resource(Files.list(root)) { entries =>
      entries.iterator.asScala
        .filter(Files.isDirectory(_))
        .filter(_.getFileName.toString.startsWith(InstancePrefix))
        .filter(instance => !isOwnerAlive(instance))
        .foreach { abandoned =>
          quietly(stopCommand(abandoned))
          deleteRecursively(abandoned)
        }
    }

  private def isOwnerAlive(instance: Path): Boolean = {
    val marker = instance.resolve(OwnerMarker)
    Files.exists(marker) &&
    Files.readString(marker).trim.toLongOption.exists(pid => ProcessHandle.of(pid).isPresent)
  }

  /** Under `target/`, so it is gitignored, obvious, and removed by `sbt clean`. */
  private def targetDirectory(): Path =
    Files.createDirectories(Path.of("target", "test-postgres"))

  /** Resolved from PATH rather than hard-coded, because the nix store path differs per
    * machine and per flake update.
    */
  def binary(name: String): String =
    Option(System.getenv("PATH"))
      .getOrElse("")
      .split(java.io.File.pathSeparatorChar)
      .iterator
      .map(Path.of(_).resolve(name))
      .find(Files.isExecutable)
      .map(_.toString)
      .getOrElse(
        throw IllegalStateException(
          s"`$name` is not on PATH. The schema tests need PostgreSQL 16 and openssl — run " +
            "them inside `nix develop` (see flake.nix), which is what the README tells you to do. If " +
            "sbt was already running when you added it, restart it: the server keeps the " +
            "environment it started with."
        )
      )

  /** There is a window between closing the socket and Postgres binding the port. Accepted:
    * the alternative is a unix socket, which the JDBC driver cannot speak without a native
    * dependency.
    */
  private def freePort(): Int =
    Using.resource(ServerSocket(0))(_.getLocalPort)

  def execute(command: Seq[String]): Unit = {
    val process = ProcessBuilder(command*).redirectErrorStream(true).start()
    val output  = String(process.getInputStream.readAllBytes())
    val status  = process.waitFor()
    if status != 0 then
      throw IllegalStateException(
        s"${command.headOption.getOrElse("command")} failed with status $status:\n$output"
      )
  }

  /** For teardown, where a failure means the thing we wanted gone was already gone. */
  def quietly(command: Seq[String]): Unit =
    try execute(command)
    catch case _: IllegalStateException => ()

  /** Tolerates entries vanishing mid-walk: a tree being torn down by its own server, or
    * by another test JVM's sweep, loses files while this walks it.
    */
  def deleteRecursively(path: Path): Unit = {
    val _ = Files.walkFileTree(
      path,
      new java.nio.file.SimpleFileVisitor[Path] {
        override def visitFile(
            file: Path,
            attributes: java.nio.file.attribute.BasicFileAttributes
        ): java.nio.file.FileVisitResult = {
          val _ = Files.deleteIfExists(file)
          java.nio.file.FileVisitResult.CONTINUE
        }

        override def visitFileFailed(
            file: Path,
            failure: java.io.IOException
        ): java.nio.file.FileVisitResult =
          failure match {
            case _: java.nio.file.NoSuchFileException => java.nio.file.FileVisitResult.CONTINUE
            case other                                => throw other
          }

        override def postVisitDirectory(
            directory: Path,
            failure: java.io.IOException
        ): java.nio.file.FileVisitResult =
          Option(failure) match {
            case None | Some(_: java.nio.file.NoSuchFileException) =>
              val _ = Files.deleteIfExists(directory)
              java.nio.file.FileVisitResult.CONTINUE
            case Some(other) => throw other
          }
      }
    )
  }
}

/** SQLSTATE codes the schema tests assert on.
  *
  * Asserting the code rather than the message keeps a test about the *constraint* and not
  * about Postgres's wording, which changes between versions.
  */
object SqlState {
  val UniqueViolation     = "23505"
  val ForeignKeyViolation = "23503"
  val CheckViolation      = "23514"
  val NotNullViolation    = "23502"

  /** Runs `block` and returns the SQLSTATE of the constraint violation it raised. */
  def violationOf(block: => Any): String =
    try {
      val _ = block
      throw AssertionError("expected a constraint violation, but the statement succeeded")
    } catch case e: SQLException => e.getSQLState
}
