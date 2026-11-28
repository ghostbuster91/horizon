package horizon.ingest

import cats.effect.{ExitCode, IO, IOApp, Resource}
import skunk.Session

import horizon.db.Sessions
import horizon.git.GitMirrors
import horizon.objects.{ObjectStore, S3ObjectStore}

/** The worker role of spec §4's "one binary, two roles" (the `api` role doesn't exist
  * yet). Loads [[WorkerConfig]] from the environment, builds the three things
  * [[IngestWorker]] needs — a session pool, an object store, git mirrors — the same way
  * ingest's own test harness does, and polls forever via [[IngestWorkerLoop]].
  */
object Main extends IOApp {

  private type Resources = (Resource[IO, Session[IO]], ObjectStore[IO], GitMirrors[IO])

  override def run(args: List[String]): IO[ExitCode] =
    WorkerConfig.fromEnv.load[IO].flatMap(startWorker)

  private def startWorker(config: WorkerConfig): IO[ExitCode] =
    resources(config)
      .use { case (sessions, objects, git) =>
        val worker =
          IngestWorker.instance(sessions, objects, git, config.workerId, config.maxAttempts)
        IngestWorkerLoop.run(worker, config.minPollInterval, config.maxPollInterval)
      }
      .as(ExitCode.Success)

  private def resources(config: WorkerConfig): Resource[IO, Resources] =
    for {
      sessions <- Sessions.pooled(config.db)
      objects  <- S3ObjectStore.instance(config.s3)
      git      <- Resource.eval(GitMirrors.instance(config.mirrorRoot))
    } yield (sessions, objects, git)
}
