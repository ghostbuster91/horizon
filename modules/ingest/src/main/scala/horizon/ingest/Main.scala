package horizon.ingest

import cats.effect.{ExitCode, IO, IOApp, Resource}
import org.slf4j.LoggerFactory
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

  private val logger = LoggerFactory.getLogger("horizon.ingest.Main")

  private type Resources = (Resource[IO, Session[IO]], ObjectStore[IO], GitMirrors[IO])

  override def run(args: List[String]): IO[ExitCode] =
    WorkerConfig.fromEnv.load[IO].flatMap(startWorker)

  private def startWorker(config: WorkerConfig): IO[ExitCode] =
    for {
      migrated <- Migrations.run(config.db)
      _        <-
        IO(
          logger.info(
            s"Database migrations ready (applied=${migrated.applied}, version=${migrated.schemaVersion.getOrElse("none")})"
          )
        )
      _ <- Buckets.provision(config.s3)
      _ <- IO(logger.info(s"S3 bucket '${config.s3.bucket}' provisioned"))
      _ <- resources(config).use { case (sessions, objects, git) =>
             val worker =
               IngestWorker.instance(sessions, objects, git, config.workerId, config.maxAttempts)
             val gc          = SnapshotGc.instance(sessions, objects, config.gc)
             val maintenance =
               for {
                 reaped <- sessions.use(session =>
                             IngestJobs
                               .sql(session)
                               .reclaimStale(config.leaseTimeout, config.maxAttempts)
                           )
                 _ <- IO.whenA(reaped > 0)(
                        IO(logger.warn(s"Reclaimed $reaped stale running ingest job(s)"))
                      )
                 report <- gc.runOnce
                 _      <-
                   IO.whenA(
                     report.totalDroppedSnapshots > 0 || report.uploadsAbandoned > 0 ||
                       report.oauthAttemptsDeleted > 0 || report.sessionsDeleted > 0
                   ) {
                     IO(
                       logger.info(
                         s"GC sweep complete: branchHeads=${report.branchHeadDropped} " +
                           s"releases=${report.releaseDropped} failed=${report.failedDropped} " +
                           s"blobs=${report.blobsDeleted} uploadsAbandoned=${report.uploadsAbandoned} " +
                           s"oauthDeleted=${report.oauthAttemptsDeleted} sessionsDeleted=${report.sessionsDeleted}"
                       )
                     )
                   }
               } yield ()
             IO(logger.info(s"Starting Horizon ingest worker '${config.workerId}'")) *>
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
