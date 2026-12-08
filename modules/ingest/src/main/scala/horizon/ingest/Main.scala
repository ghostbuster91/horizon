package horizon.ingest

import cats.effect.{ExitCode, IO, IOApp, Resource}
import skunk.Session

import horizon.db.{Migrations, Sessions}
import horizon.objects.{Buckets, ObjectStore, S3ObjectStore}
import horizon.telemetry.{Log, LogContext, Telemetry}

/** The worker role of spec §4's "one binary, two roles" (`horizon.api.Main` is the
  * other). Loads [[WorkerConfig]] from the environment, runs database migrations and
  * S3 bucket/lifecycle provisioning, builds the session pool and object store, and runs [[IngestWorkerLoop]] alongside periodic stale-job reaping and
  * [[SnapshotGc]] sweeps.
  */
object Main extends IOApp {

  private type Resources = (Resource[IO, Session[IO]], ObjectStore[IO])

  override def run(args: List[String]): IO[ExitCode] =
    Telemetry.fromEnv("horizon-worker", Option(runtime).map(_.metrics)).use(runWith)

  /** The role, tracing and measuring through `telemetry` (ADR 0032): [[run]] builds it
    * from the environment; a deployment's own entrypoint may hand in another.
    */
  def runWith(telemetry: Telemetry): IO[ExitCode] =
    for {
      config  <- WorkerConfig.fromEnv.load[IO]
      context <- LogContext.instance(telemetry.tracer)
      metrics <- JobMetrics.instance(telemetry.meter)
      exit    <- startWorker(config, context, telemetry, metrics)
    } yield exit

  private def startWorker(
      config: WorkerConfig,
      context: LogContext,
      telemetry: Telemetry,
      metrics: JobMetrics
  ): IO[ExitCode] = {
    val logger = Log.instance[IO]("horizon.ingest.Main", context.current)
    for {
      migrated <- Migrations.run(config.db)
      _        <-
        logger.info(
          s"Database migrations ready (applied=${migrated.applied}, version=${migrated.schemaVersion.getOrElse("none")})"
        )
      _ <-
        if config.provisionBucket then
          Buckets.provision(config.s3) *>
            logger.info(s"S3 bucket '${config.s3.bucket}' provisioned")
        else
          logger.info(
            s"S3 bucket '${config.s3.bucket}' is managed elsewhere (HORIZON_S3_PROVISION_BUCKET=false)"
          )
      _ <- resources(config, telemetry).use { case (sessions, objects) =>
             val worker =
               IngestWorker.instance(
                 sessions,
                 objects,
                 config.workerId,
                 config.maxAttempts,
                 context = context,
                 tracer = telemetry.tracer,
                 metrics = metrics
               )
             val gc          = SnapshotGc.instance(sessions, objects, config.gc)
             val maintenance =
               for {
                 reaped <- sessions.use(session =>
                             IngestJobs
                               .sql(session)
                               .reclaimStale(config.leaseTimeout, config.maxAttempts)
                           )
                 _ <- IO.whenA(reaped > 0)(
                        logger.warn(s"Reclaimed $reaped stale running ingest job(s)")
                      )
                 report <- gc.runOnce
                 _      <-
                   IO.whenA(
                     report.totalDroppedSnapshots > 0 || report.sourceTextsDeleted > 0 ||
                       report.searchTextsPruned > 0 || report.uploadsAbandoned > 0 ||
                       report.dependencyListsDropped > 0 || report.untrackedListsDropped > 0 ||
                       report.oauthAttemptsDeleted > 0 ||
                       report.sessionsDeleted > 0
                   ) {
                     logger.info(
                       s"GC sweep complete: idleRetired=${report.idleRetired} " +
                         s"branchHeads=${report.branchHeadDropped} " +
                         s"releases=${report.releaseDropped} failed=${report.failedDropped} " +
                         s"blobs=${report.blobsDeleted} sourceTexts=${report.sourceTextsDeleted} " +
                         s"searchTextsPruned=${report.searchTextsPruned} " +
                         s"uploadsAbandoned=${report.uploadsAbandoned} " +
                         s"dependencyListsDropped=${report.dependencyListsDropped} " +
                         s"untrackedListsDropped=${report.untrackedListsDropped} " +
                         s"oauthDeleted=${report.oauthAttemptsDeleted} sessionsDeleted=${report.sessionsDeleted}"
                     )
                   }
               } yield ()
             val loop = IngestWorkerLoop.instance(context)
             logger.info(s"Starting Horizon ingest worker '${config.workerId}'") *>
               DbSizeMetrics
                 .register(sessions, telemetry, logger)
                 .surround(
                   loop
                     .runMaintenance(config.maintenanceInterval)(maintenance)
                     .background
                     .use(_ => loop.run(worker, config.minPollInterval, config.maxPollInterval))
                 )
           }
    } yield ExitCode.Success
  }

  private def resources(config: WorkerConfig, telemetry: Telemetry): Resource[IO, Resources] =
    for {
      sessions <- Sessions.pooled(config.db, telemetry.tracer, telemetry.meter)
      objects  <- S3ObjectStore.instance(config.s3)
    } yield (sessions, objects)
}
