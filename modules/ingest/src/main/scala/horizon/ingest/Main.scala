package horizon.ingest

import cats.effect.{ExitCode, IO, IOApp, Resource}
import skunk.Session

import horizon.db.{Migrations, Sessions}
import horizon.git.GitMirrors
import horizon.objects.{Buckets, ObjectStore, S3ObjectStore}

/** The worker role of spec §4's "one binary, two roles" (`horizon.api.Main` is the
  * other). Loads [[WorkerConfig]] from the environment, runs database migrations and
  * S3 bucket/lifecycle provisioning, builds the session pool, object store, and git
  * mirrors, and runs [[IngestWorkerLoop]] alongside periodic stale-job reaping and
  * [[SnapshotGc]] sweeps.
  */
object Main extends IOApp {

  private type Resources = (Resource[IO, Session[IO]], ObjectStore[IO], GitMirrors[IO])

  override def run(args: List[String]): IO[ExitCode] =
    WorkerConfig.fromEnv.load[IO].flatMap(startWorker)

  private def startWorker(config: WorkerConfig): IO[ExitCode] =
    for {
      _ <- Migrations.run(config.db)
      _ <- Buckets.provision(config.s3)
      _ <- resources(config).use { case (sessions, objects, git) =>
             val worker =
               IngestWorker.instance(sessions, objects, git, config.workerId, config.maxAttempts)
             val gc          = SnapshotGc.instance(sessions, objects, config.gc)
             val maintenance =
               sessions.use(session =>
                 IngestJobs.sql(session).reclaimStale(config.leaseTimeout, config.maxAttempts)
               ) *> gc.runOnce.void
             IngestWorkerLoop
               .runMaintenance(config.maintenanceInterval)(maintenance)
               .background
               .use(_ =>
                 IngestWorkerLoop.run(worker, config.minPollInterval, config.maxPollInterval)
               )
           }
    } yield ExitCode.Success

  private def resources(config: WorkerConfig): Resource[IO, Resources] =
    for {
      sessions <- Sessions.pooled(config.db)
      objects  <- S3ObjectStore.instance(config.s3)
      git      <- Resource.eval(GitMirrors.instance(config.mirrorRoot, config.gitCredentials))
    } yield (sessions, objects, git)
}
