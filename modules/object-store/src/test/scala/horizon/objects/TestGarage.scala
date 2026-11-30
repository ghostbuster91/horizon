package horizon.objects

import java.io.File
import java.net.{ServerSocket, URI}
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.Using

/** A throwaway S3 server for the object-store tests.
  *
  * Like the schema tests and their Postgres cluster: the thing under test is how we talk to
  * an S3 API, so an in-memory double would assert only that our own stub agrees with
  * itself. What actually goes wrong lives in the protocol — SigV4 over a presigned URL
  * with the right signed headers, whether a 404 arrives as a typed exception or a bare
  * status, continuation tokens, bulk delete — and a mock has an opinion on none of it.
  *
  * **Garage**, not MinIO. docs/spec.md §3 named MinIO; nixpkgs refuses to build it, marked
  * insecure with a list of unfixed CVEs and abandoned by upstream, and points at Garage as
  * a replacement. It is also a closer match to how this would really be deployed: one
  * binary, local disks, no object-storage cluster to operate.
  *
  * The binary comes from the nix devShell (see flake.nix). Its absence is a **failure**,
  * not a skipped test.
  *
  * Lifetime is why modules/object-store forks its test JVM (see build.sbt): the server is
  * stopped by a shutdown hook, and the sbt server's JVM never exits.
  */
object TestGarage {

  /** A bucket of this suite's own, so suites cannot see each other's objects — and so the
    * prefix-delete tests cannot sweep away another suite's fixtures.
    *
    * Not created here. Creating it is [[Buckets.provision]]'s job, which the suites call,
    * because "the bucket gets made" is behaviour worth testing rather than harness setup.
    */
  def bucket(name: String): S3Config =
    S3Config.selfHosted(
      endpoint = URI.create(s"http://127.0.0.1:${server.s3Port}"),
      bucket = bucketName(name),
      region = Garage.Region,
      credentials = S3Credentials(Garage.AccessKeyId, Garage.SecretAccessKey)
    )

  /** S3 bucket names are lowercase, and dashes are the only punctuation. */
  private def bucketName(name: String): String = {
    val sanitized =
      name.toLowerCase.map(character => if (character.isLetterOrDigit) character else '-')
    s"$sanitized-${counter.incrementAndGet()}"
  }

  private val counter = AtomicInteger(0)

  private lazy val server: Garage = Garage.start()
}

private final class Garage(instanceDir: Path, process: Process, val s3Port: Int) {

  def stop(): Unit = {
    val _ = process.destroyForcibly().waitFor()
    Garage.deleteRecursively(instanceDir)
  }
}

private object Garage {

  /** Garage signs with a region like any S3 implementation; it just has to match what the
    * server was configured with, and `garage` is its own default.
    */
  val Region = "garage"

  /** Fixed credentials, imported rather than generated, so the harness never has to parse
    * them out of command output. The format is Garage's: `GK` plus 12 hex-encoded bytes,
    * and a 32-byte hex secret.
    */
  val AccessKeyId     = "GK0123456789abcdef01234567"
  val SecretAccessKey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

  private val Zone = "horizon-test"

  /** Holds the pid of the JVM that started a server, so a later run can tell an abandoned
    * instance from one a parallel run is still using.
    */
  private val OwnerMarker = "owner.pid"

  /** And the server's own pid, because the shutdown hook that would stop it does not run
    * when the JVM is killed outright.
    */
  private val ServerMarker = "garage.pid"

  private val StartupTimeoutMillis = 30_000L

  def start(): Garage = {
    val root = targetDirectory()
    sweepAbandoned(root)

    val instanceDir = claimInstanceDirectory(root)
    val rpcPort     = freePort()
    val s3Port      = freePort()
    val log         = instanceDir.resolve("server.log")
    val config      = writeConfig(instanceDir, rpcPort, s3Port)

    val process = ProcessBuilder(binary("garage"), "-c", config.toString, "server")
      .redirectErrorStream(true)
      .redirectOutput(log.toFile)
      .start()
    write(instanceDir.resolve(ServerMarker), process.pid().toString)

    val server = Garage(instanceDir, process, s3Port)
    Runtime.getRuntime.addShutdownHook(Thread(() => server.stop()))

    try {
      // A single-node cluster still has to be told that it is one: Garage starts with no
      // layout at all, and a node with no role assigned serves nothing.
      awaitStatus(config, "the node to come up")(_.contains("NO ROLE ASSIGNED"))
      val nodeId = output(config, "node", "id", "-q").takeWhile(_ != '@')
      run(config, "layout", "assign", "-z", Zone, "-c", "1G", nodeId)
      run(config, "layout", "apply", "--version", "1")
      awaitStatus(config, "the layout to take effect")(_.contains(Zone))

      run(config, "key", "import", "--yes", "-n", "horizon", AccessKeyId, SecretAccessKey)
      // Buckets are created through the S3 API by our own code, which a key may only do if
      // it has been allowed to.
      run(config, "key", "allow", "--create-bucket", AccessKeyId)
      server
    } catch {
      case failure: IllegalStateException =>
        // The log, then the teardown: stopping deletes the directory it is in, and a
        // startup failure with no server log is nothing to debug from.
        val detail = serverLog(log)
        server.stop()
        throw IllegalStateException(s"${failure.getMessage}\n$detail", failure)
    }
  }

  /** Single node, one replica, SQLite.
    *
    * `replication_factor = 1` because there is one node; SQLite because the LMDB default
    * preallocates a sparse map far larger than anything a test writes.
    */
  private def writeConfig(instanceDir: Path, rpcPort: Int, s3Port: Int): Path = {
    val metadata = Files.createDirectories(instanceDir.resolve("meta"))
    val data     = Files.createDirectories(instanceDir.resolve("data"))
    val config   = instanceDir.resolve("garage.toml")
    write(
      config,
      s"""metadata_dir = "$metadata"
         |data_dir = "$data"
         |db_engine = "sqlite"
         |replication_factor = 1
         |rpc_bind_addr = "127.0.0.1:$rpcPort"
         |rpc_public_addr = "127.0.0.1:$rpcPort"
         |rpc_secret = "$SecretAccessKey"
         |
         |[s3_api]
         |s3_region = "$Region"
         |api_bind_addr = "127.0.0.1:$s3Port"
         |root_domain = ".s3.garage"
         |""".stripMargin
    )
    // The config file holds the RPC secret, and Garage refuses to read one that everybody
    // on the machine can.
    val _ = Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-------"))
    config
  }

  /** Polls `garage status` until it says what we are waiting for.
    *
    * Polling the CLI rather than the S3 port, because the S3 listener accepts connections
    * before the cluster can serve anything — the layout is what makes it usable, and
    * `status` is where that shows.
    */
  private def awaitStatus(config: Path, what: String)(ready: String => Boolean): Unit = {
    val deadline     = System.currentTimeMillis() + StartupTimeoutMillis
    def poll(): Unit = {
      val status = attempt(config, "status")
      if (!status.exists(ready)) {
        if (System.currentTimeMillis() > deadline)
          throw IllegalStateException(
            s"garage did not become ready: waited for $what\n" +
              s"--- last `garage status` ---\n${status.getOrElse("(the command itself failed)")}"
          )
        Thread.sleep(200L)
        poll()
      }
    }
    poll()
  }

  private def run(config: Path, arguments: String*): Unit = {
    val _ = output(config, arguments*)
  }

  private def output(config: Path, arguments: String*): String =
    attempt(config, arguments*).getOrElse(
      throw IllegalStateException(s"`garage ${arguments.mkString(" ")}` failed")
    )

  /** The CLI reaches the server over RPC, and needs the same config file — and the secret
    * in it — to do so. Hence `-c` on every invocation, server included: without it garage
    * looks for /etc/garage.toml and says so only in its own log.
    */
  private def attempt(config: Path, arguments: String*): Option[String] = {
    val command = binary("garage") +: "-c" +: config.toString +: arguments
    val process = ProcessBuilder(command*).redirectErrorStream(true).start()
    val printed = String(process.getInputStream.readAllBytes())
    if (process.waitFor() == 0) Some(printed.trim) else None
  }

  private def serverLog(log: Path): String =
    if (Files.exists(log)) s"--- garage log ---\n${Files.readString(log)}" else "(no garage log)"

  /** Stops and removes instances whose owning JVM is gone.
    *
    * A hard-killed test JVM runs no shutdown hook, which leaves a server holding a port
    * and a data directory. The owner pid is what distinguishes that from an instance a
    * parallel `sbt test` is still using, which must be left alone.
    */
  private def sweepAbandoned(root: Path): Unit =
    Using.resource(Files.list(root)) { entries =>
      entries.iterator.asScala
        .filter(Files.isDirectory(_))
        .filter(_.getFileName.toString.startsWith(InstancePrefix))
        .filter(instance => !isAlive(instance, OwnerMarker))
        .foreach { abandoned =>
          pidIn(abandoned, ServerMarker)
            .flatMap(pid => ProcessHandle.of(pid).toScala)
            .foreach { handle =>
              val _ = handle.destroyForcibly()
            }
          deleteRecursively(abandoned)
        }
    }

  /** A new instance directory, already carrying its owner marker when it appears.
    *
    * sbt forks a JVM per suite and runs them in parallel, and each sweeps on startup. A
    * directory created first and marked after would, in between (or while the marker is
    * half written), look abandoned to another JVM's sweep, which deletes it. So it is
    * prepared under a name the sweep ignores and renamed into place in one atomic step.
    */
  private def claimInstanceDirectory(root: Path): Path = {
    val staging = Files.createTempDirectory(root, StagingPrefix)
    write(staging.resolve(OwnerMarker), ProcessHandle.current().pid().toString)
    Files.move(
      staging,
      root.resolve(InstancePrefix + staging.getFileName.toString.stripPrefix(StagingPrefix)),
      java.nio.file.StandardCopyOption.ATOMIC_MOVE
    )
  }

  private val InstancePrefix = "garage-"
  private val StagingPrefix  = "staging-"

  private def isAlive(instance: Path, marker: String): Boolean =
    pidIn(instance, marker).exists(pid => ProcessHandle.of(pid).isPresent)

  private def pidIn(instance: Path, marker: String): Option[Long] = {
    val file = instance.resolve(marker)
    if (Files.exists(file)) Files.readString(file).trim.toLongOption else None
  }

  /** Under `target/`, so it is gitignored, obvious, and removed by `sbt clean`. */
  private def targetDirectory(): Path =
    Files.createDirectories(Path.of("target", "test-garage"))

  /** Resolved from PATH rather than hard-coded, because the nix store path differs per
    * machine and per flake update.
    *
    * The same lookup modules/db's harness does. Duplicated rather than shared: a testkit
    * module to hold fifteen lines would be a module to maintain, and these two harnesses
    * have nothing else in common.
    */
  private def binary(name: String): String =
    Option(System.getenv("PATH"))
      .getOrElse("")
      .split(File.pathSeparatorChar)
      .iterator
      .map(Path.of(_).resolve(name))
      .find(Files.isExecutable)
      .map(_.toString)
      .getOrElse(
        throw IllegalStateException(
          s"`$name` is not on PATH. The object-store tests need Garage — run them inside " +
            "`nix develop` (see flake.nix), which is what the README tells you to do. If " +
            "sbt was already running when you added it, restart it: the server keeps the " +
            "environment it started with."
        )
      )

  /** There is a window between closing the socket and Garage binding the port. Accepted:
    * asking the server which port it chose would mean parsing its log.
    */
  private def freePort(): Int =
    Using.resource(ServerSocket(0))(_.getLocalPort)

  private def write(path: Path, contents: String): Unit = {
    val _ = Files.writeString(path, contents)
  }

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
