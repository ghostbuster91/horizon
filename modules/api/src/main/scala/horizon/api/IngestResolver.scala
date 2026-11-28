package horizon.api

import java.time.Instant
import java.util.UUID

import scala.concurrent.duration.*

import cats.effect.IO
import skunk.codec.all.*
import skunk.implicits.*
import zio.ZIO
import zio.query.ZQuery

import horizon.auth.UploadTokens
import horizon.db.*
import horizon.ingest.{IndexUploads, RepoCoordinates}
import horizon.scip.RepoId

final case class IngestJob(
    id: String,
    status: GqlJobStatus,
    snapshot: ZQuery[ViewerContext, Throwable, Option[Snapshot]],
    documentsIngested: Int,
    attempts: Int,
    lastError: Option[String],
    createdAt: Instant,
    updatedAt: Instant
)

/** Spec §6's ingest control plane: the GraphQL face on `modules/ingest`'s
  * `IndexUploads`/`IngestJobs`, plus the one query that module does not own
  * (`ingestJob(id)` is a read spec §6 asks for; `IngestJobs` only ever claims and updates).
  *
  * `createIndexUpload` and `finalizeIndexUpload` are CI-only (spec §5's "CI uploads, GHE
  * Actions OIDC, no shared secrets" — this module does not also invent a human-upload
  * permission model spec §5 never describes). The bearer credential is checked twice in
  * order: the primary path (GHE Actions OIDC, matched against the repository *this
  * mutation names*, not just any repo the token happens to claim) and the fallback
  * (`UploadTokens`, spec §5's "non-Actions runners" path) — exactly spec §5's two
  * mechanisms, in the priority order it states them.
  */
object IngestResolver {

  private val PresignTtl: FiniteDuration = 15.minutes

  def createIndexUpload(
      args: CreateIndexUploadArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, IndexUpload] =
    ZQuery.fromZIO(ZIO.service[ViewerContext]).flatMap { viewer =>
      ZQuery.fromZIO(Bridge.task(create(viewer, args, env))(using env.resources.ioRuntime))
    }

  def finalizeIndexUpload(
      args: FinalizeIndexUploadArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, IngestJob] =
    ZQuery.fromZIO(ZIO.service[ViewerContext]).flatMap { viewer =>
      ZQuery.fromZIO(Bridge.task(finalize(viewer, args, env))(using env.resources.ioRuntime))
    }

  def ingestJob(
      args: IngestJobArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[IngestJob]] =
    ZQuery.fromZIO(Bridge.task(loadJob(env, args.id))(using env.resources.ioRuntime))

  private def create(
      viewer: ViewerContext,
      args: CreateIndexUploadArgs,
      env: Env
  ): IO[IndexUpload] = {
    val input       = args.input
    val coordinates = RepoCoordinates(
      org = input.repo.org,
      name = input.repo.name,
      cloneUrl = input.repo.cloneUrl,
      defaultBranch = input.repo.defaultBranch,
      visibility = Mappings.visibility(input.repo.visibility)
    )
    val expectedRepo = s"${input.repo.org}/${input.repo.name}"
    env.resources.pool.use { session =>
      val uploads = IndexUploads.sql(session, env.resources.objects)
      for {
        repoId  <- horizon.ingest.SnapshotWriter.sql(session).upsertRepo(coordinates)
        _       <- authorizeCi(env, session, viewer.identity, repoId, expectedRepo)
        created <- uploads.create(
                     coordinates,
                     input.commitSha,
                     input.ref,
                     Mappings.snapshotKind(input.kind),
                     input.toolName,
                     input.sizeBytes.toLong,
                     PresignTtl
                   )
      } yield IndexUpload(
        created.id.value.toString,
        created.presigned.url,
        created.presigned.expiresAt
      )
    }
  }

  private def finalize(
      viewer: ViewerContext,
      args: FinalizeIndexUploadArgs,
      env: Env
  ): IO[IngestJob] =
    for {
      uploadId <- parseUploadId(args.uploadId)
      job      <- env.resources.pool.use { session =>
               val uploads = IndexUploads.sql(session, env.resources.objects)
               for {
                 row     <- uploads.load(uploadId)
                 expected = s"${row.repo.org}/${row.repo.name}"
                 _       <- authorizeCi(env, session, viewer.identity, row.repoId, expected)
                 result  <- uploads.finalize(uploadId)
                 jobId   <- result match {
                            case Right(id)     => IO.pure(id)
                            case Left(failure) => IO.raiseError(GraphQLError(describe(failure)))
                          }
                 loaded <- loadJobRow(session, jobId)
               } yield loaded
             }
      result <- job match {
                  case Some(row) => IO.pure(toJob(row, env))
                  case None      =>
                    IO.raiseError(GraphQLError("ingest job vanished immediately after creation"))
                }
    } yield result

  private def authorizeCi(
      env: Env,
      session: skunk.Session[IO],
      identity: RequestIdentity,
      repoId: RepoId,
      expectedRepo: String
  ): IO[Unit] =
    identity match {
      case RequestIdentity.Bearer(token) =>
        env.resources.gheActionsOidc.validate(token, expectedRepo).flatMap {
          case Right(_)   => IO.unit
          case Left(oidc) =>
            UploadTokens.sql(session).verify(token, repoId).flatMap {
              case Some(_) => IO.unit
              case None    =>
                IO.raiseError(
                  GraphQLError(s"not authorized to upload for $expectedRepo (OIDC: $oidc)")
                )
            }
        }
      case _ =>
        IO.raiseError(
          GraphQLError("CI uploads require a CI credential (OIDC token or upload token)")
        )
    }

  private def parseUploadId(raw: String): IO[UploadId] =
    IO(UploadId(UUID.fromString(raw))).adaptError { case _: IllegalArgumentException =>
      GraphQLError(s"not a valid upload id: $raw")
    }

  private def describe(failure: horizon.ingest.FinalizeError): String = failure match {
    case horizon.ingest.FinalizeError.UploadNotFound   => "no such upload"
    case horizon.ingest.FinalizeError.AlreadyAbandoned => "upload expired before it was finalized"
    case horizon.ingest.FinalizeError.Expired          => "upload's presigned URL has expired"
    case horizon.ingest.FinalizeError.NotUploaded      =>
      "no object was ever uploaded to the presigned URL"
    case horizon.ingest.FinalizeError.SizeMismatch(d, a) =>
      s"declared size $d does not match uploaded size $a"
  }

  private final case class JobRow(
      id: IngestJobId,
      status: JobStatus,
      snapshotId: Option[SnapshotId],
      documentsIngested: Int,
      attempts: Int,
      lastError: Option[String],
      createdAt: Instant,
      updatedAt: Instant
  )

  private def loadJob(env: Env, rawId: String): IO[Option[IngestJob]] =
    rawId.toLongOption match {
      case None     => IO.pure(None)
      case Some(id) =>
        env.resources.pool
          .use(session => loadJobRow(session, IngestJobId(id)))
          .map(_.map(toJob(_, env)))
    }

  private def loadJobRow(session: skunk.Session[IO], id: IngestJobId): IO[Option[JobRow]] =
    session.option(Statements.byId)(id)

  private def toJob(row: JobRow, env: Env): IngestJob =
    IngestJob(
      id = row.id.value.toString,
      status = Mappings.jobStatus(row.status),
      snapshot = row.snapshotId.fold(ZQuery.succeed(Option.empty[Snapshot]))(snapshotOf(_, env)),
      documentsIngested = row.documentsIngested,
      attempts = row.attempts,
      lastError = row.lastError,
      createdAt = row.createdAt,
      updatedAt = row.updatedAt
    )

  private def snapshotOf(
      id: SnapshotId,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[Snapshot]] =
    ZQuery.fromZIO(Bridge.task(fetchSnapshotById(env, id))(using env.resources.ioRuntime))

  private final case class FullSnapshotRow(
      repoId: RepoId,
      repoOrg: String,
      repoName: String,
      cloneUrl: String,
      defaultBranch: String,
      commitSha: String,
      toolName: String,
      toolVersion: String,
      indexedAt: Option[Instant],
      sentinelRatio: Option[Double]
  )

  private def fetchSnapshotById(env: Env, id: SnapshotId): IO[Option[Snapshot]] =
    env.resources.pool
      .use(session => session.option(Statements.snapshotById)(id))
      .map(_.map { row =>
        SnapshotResolver.build(
          SnapshotRow(
            id = id,
            repoId = row.repoId,
            repoOrg = row.repoOrg,
            repoName = row.repoName,
            cloneUrl = row.cloneUrl,
            commitSha = row.commitSha,
            toolName = row.toolName,
            toolVersion = row.toolVersion,
            indexedAt = row.indexedAt,
            sentinelRatio = row.sentinelRatio
          ),
          env
        )
      })

  private object Statements {
    private val jobDecoder: skunk.Decoder[JobRow] =
      (Codecs.ingestJobId *: Codecs.jobStatus *: Codecs.snapshotId.opt *: int4 *: int4 *: text.opt *:
        Codecs.instant *: Codecs.instant).map {
        case (id, status, snapshotId, documents, attempts, lastError, createdAt, updatedAt) =>
          JobRow(id, status, snapshotId, documents, attempts, lastError, createdAt, updatedAt)
      }

    val byId: skunk.Query[IngestJobId, JobRow] =
      sql"""SELECT id, status, snapshot_id, documents_ingested, attempts, last_error,
                   created_at, updated_at
              FROM ingest_job WHERE id = ${Codecs.ingestJobId}"""
        .query(jobDecoder)

    private val fullSnapshotDecoder: skunk.Decoder[FullSnapshotRow] =
      (Codecs.repoId *: text *: text *: text *: text *: text *: text *: text *:
        Codecs.instant.opt *: float8.opt).map {
        case (
              repoId,
              org,
              name,
              cloneUrl,
              defaultBranch,
              commitSha,
              toolName,
              toolVersion,
              indexedAt,
              ratio
            ) =>
          FullSnapshotRow(
            repoId,
            org,
            name,
            cloneUrl,
            defaultBranch,
            commitSha,
            toolName,
            toolVersion,
            indexedAt,
            ratio
          )
      }

    val snapshotById: skunk.Query[SnapshotId, FullSnapshotRow] =
      sql"""SELECT r.id, r.ghe_org, r.ghe_name, r.clone_url, r.default_branch,
                   s.commit_sha, s.tool_name, s.tool_version, s.indexed_at, s.sentinel_ratio
              FROM snapshot s JOIN repo r ON r.id = s.repo_id
             WHERE s.id = ${Codecs.snapshotId}"""
        .query(fullSnapshotDecoder)
  }
}
