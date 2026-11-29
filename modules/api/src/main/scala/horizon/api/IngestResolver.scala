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
    ZQuery.fromZIO(ZIO.service[ViewerContext]).flatMap { viewer =>
      ZQuery.fromZIO(Bridge.task(loadJob(viewer, env, args.id))(using env.resources.ioRuntime))
    }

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
    for {
      _       <- validateCreateInput(input)
      created <- env.resources.pool.use { session =>
                   val uploads = IndexUploads.sql(session, env.resources.objects)
                   // Authorize *before* touching the `repo` table: `upsertRepo` updates
                   // visibility and clone_url on conflict, so running it beforehand would
                   // let an unauthorized caller declassify a private repo or overwrite its
                   // clone URL even when authorization rejects the request.
                   authorizeCiForRepo(
                     env,
                     session,
                     viewer.identity,
                     input.repo.org,
                     input.repo.name
                   ) *>
                     uploads.create(
                       coordinates,
                       input.commitSha,
                       input.ref,
                       Mappings.snapshotKind(input.kind),
                       input.toolName,
                       input.sizeBytes,
                       PresignTtl
                     )
                 }
    } yield IndexUpload(
      created.id.value.toString,
      created.presigned.url,
      created.presigned.expiresAt
    )
  }

  private def validateCreateInput(input: CreateIndexUploadInput): IO[Unit] = {
    val cloneUrl = input.repo.cloneUrl
    val validUrl =
      cloneUrl.startsWith("https://") ||
        cloneUrl.startsWith("http://") ||
        cloneUrl.startsWith("ssh://") ||
        cloneUrl.startsWith("git@")
    if input.sizeBytes <= 0 then IO.raiseError(GraphQLError("sizeBytes must be positive"))
    else if !validUrl then
      IO.raiseError(GraphQLError("cloneUrl must use an https, http, or ssh git URL"))
    else IO.unit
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
                 row <- uploads.loadOption(uploadId).flatMap {
                          case Some(found) => IO.pure(found)
                          case None        =>
                            IO.raiseError(
                              GraphQLError(describe(horizon.ingest.FinalizeError.UploadNotFound))
                            )
                        }
                 expected = s"${row.repo.org}/${row.repo.name}"
                 _       <- authorizeCi(env, session, viewer.identity, Some(row.repoId), expected)
                 result  <- uploads.finalize(uploadId)
                 jobId   <- result match {
                            case Right(id)     => IO.pure(id)
                            case Left(failure) => IO.raiseError(GraphQLError(describe(failure)))
                          }
                 loaded <- loadJobRow(session, jobId)
               } yield loaded
             }
      result <- job match {
                  case Some(row) => IO.pure(toJob(row, allowPrivateSnapshot = true, env))
                  case None      =>
                    IO.raiseError(GraphQLError("ingest job vanished immediately after creation"))
                }
    } yield result

  private def authorizeCiForRepo(
      env: Env,
      session: skunk.Session[IO],
      identity: RequestIdentity,
      org: String,
      name: String
  ): IO[Unit] = {
    val expectedRepo = s"$org/$name"
    identity match {
      case RequestIdentity.Bearer(token) =>
        env.resources.gheActionsOidc.validate(token, expectedRepo).flatMap {
          case Right(_)   => IO.unit
          case Left(oidc) =>
            session.option(Statements.findRepoId)((org, name)).flatMap {
              case Some(repoId) => verifyUploadToken(session, token, repoId, expectedRepo, oidc)
              case None         =>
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
  }

  private def authorizeCi(
      env: Env,
      session: skunk.Session[IO],
      identity: RequestIdentity,
      repoId: Option[RepoId],
      expectedRepo: String
  ): IO[Unit] =
    identity match {
      case RequestIdentity.Bearer(token) =>
        env.resources.gheActionsOidc.validate(token, expectedRepo).flatMap {
          case Right(_)   => IO.unit
          case Left(oidc) =>
            repoId match {
              case Some(id) => verifyUploadToken(session, token, id, expectedRepo, oidc)
              case None     =>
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

  private def verifyUploadToken(
      session: skunk.Session[IO],
      token: String,
      repoId: RepoId,
      expectedRepo: String,
      oidcError: horizon.auth.OidcError
  ): IO[Unit] =
    UploadTokens.sql(session).verify(token, repoId).flatMap {
      case Some(_) => IO.unit
      case None    =>
        IO.raiseError(
          GraphQLError(s"not authorized to upload for $expectedRepo (OIDC: $oidcError)")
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
      updatedAt: Instant,
      repoId: RepoId,
      repoOrg: String,
      repoName: String,
      repoVisibility: Visibility
  )

  private def loadJob(viewer: ViewerContext, env: Env, rawId: String): IO[Option[IngestJob]] =
    (viewer.identity, rawId.toLongOption) match {
      case (RequestIdentity.Anonymous, _) => IO.pure(None)
      case (_, None)                      => IO.pure(None)
      case (identity, Some(id))           =>
        env.resources.pool.use { session =>
          loadJobRow(session, IngestJobId(id)).flatMap {
            case None      => IO.pure(None)
            case Some(row) =>
              identity match {
                case RequestIdentity.Human(_) =>
                  if row.repoVisibility == Visibility.Private then IO.pure(None)
                  else IO.pure(Some(toJob(row, allowPrivateSnapshot = false, env)))
                case bearer: RequestIdentity.Bearer =>
                  val expected = s"${row.repoOrg}/${row.repoName}"
                  authorizeCi(env, session, bearer, Some(row.repoId), expected).attempt.map {
                    case Right(_) => Some(toJob(row, allowPrivateSnapshot = true, env))
                    case Left(_)  => None
                  }
                case RequestIdentity.Anonymous => IO.pure(None)
              }
          }
        }
    }

  private def loadJobRow(session: skunk.Session[IO], id: IngestJobId): IO[Option[JobRow]] =
    session.option(Statements.byId)(id)

  private def toJob(row: JobRow, allowPrivateSnapshot: Boolean, env: Env): IngestJob =
    IngestJob(
      id = row.id.value.toString,
      status = Mappings.jobStatus(row.status),
      snapshot = row.snapshotId.fold(ZQuery.succeed(Option.empty[Snapshot]))(
        snapshotOf(_, row.repoId, allowPrivateSnapshot, env)
      ),
      documentsIngested = row.documentsIngested,
      attempts = row.attempts,
      lastError = row.lastError,
      createdAt = row.createdAt,
      updatedAt = row.updatedAt
    )

  private def snapshotOf(
      id: SnapshotId,
      repoId: RepoId,
      allowPrivateSnapshot: Boolean,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[Snapshot]] =
    ZQuery.fromZIO(
      Bridge.task(fetchSnapshotById(env, id, repoId, allowPrivateSnapshot))(using
        env.resources.ioRuntime
      )
    )

  private final case class FullSnapshotRow(
      repoId: RepoId,
      repoOrg: String,
      repoName: String,
      cloneUrl: String,
      defaultBranch: String,
      commitSha: String,
      ref: String,
      kind: SnapshotKind,
      toolName: String,
      toolVersion: String,
      indexedAt: Option[Instant],
      sentinelRatio: Option[Double]
  )

  private def fetchSnapshotById(
      env: Env,
      id: SnapshotId,
      repoId: RepoId,
      allowPrivateSnapshot: Boolean
  ): IO[Option[Snapshot]] = {
    val query =
      if allowPrivateSnapshot then Statements.readySnapshotByIdForRepo
      else Statements.visibleReadySnapshotByIdForRepo
    env.resources.pool
      .use(session => session.option(query)((id, repoId)))
      .map(_.map { row =>
        SnapshotResolver.build(
          SnapshotRow(
            id = id,
            repoId = row.repoId,
            repoOrg = row.repoOrg,
            repoName = row.repoName,
            cloneUrl = row.cloneUrl,
            commitSha = row.commitSha,
            ref = row.ref,
            kind = row.kind,
            toolName = row.toolName,
            toolVersion = row.toolVersion,
            indexedAt = row.indexedAt,
            sentinelRatio = row.sentinelRatio
          ),
          env
        )
      })
  }

  private object Statements {
    val findRepoId: skunk.Query[(String, String), RepoId] =
      sql"""SELECT id FROM repo
             WHERE lower(ghe_org) = lower($text) AND lower(ghe_name) = lower($text)"""
        .query(Codecs.repoId)

    private val jobDecoder: skunk.Decoder[JobRow] =
      (Codecs.ingestJobId *: Codecs.jobStatus *: Codecs.snapshotId.opt *: int4 *: int4 *: text.opt *:
        Codecs.instant *: Codecs.instant *: Codecs.repoId *: text *: text *: Codecs.visibility)
        .map {
          case (
                id,
                status,
                snapshotId,
                documents,
                attempts,
                lastError,
                createdAt,
                updatedAt,
                repoId,
                org,
                name,
                visibility
              ) =>
            JobRow(
              id,
              status,
              snapshotId,
              documents,
              attempts,
              lastError,
              createdAt,
              updatedAt,
              repoId,
              org,
              name,
              visibility
            )
        }

    val byId: skunk.Query[IngestJobId, JobRow] =
      sql"""SELECT j.id, j.status, j.snapshot_id, j.documents_ingested, j.attempts, j.last_error,
                   j.created_at, j.updated_at, r.id, r.ghe_org, r.ghe_name, r.visibility
              FROM ingest_job j
              JOIN index_upload iu ON iu.id = j.upload_id
              JOIN repo r ON r.id = iu.repo_id
             WHERE j.id = ${Codecs.ingestJobId}"""
        .query(jobDecoder)

    private val fullSnapshotDecoder: skunk.Decoder[FullSnapshotRow] =
      (Codecs.repoId *: text *: text *: text *: text *: text *: text *: Codecs.snapshotKind *: text *:
        text *: Codecs.instant.opt *: float8.opt).map {
        case (
              repoId,
              org,
              name,
              cloneUrl,
              defaultBranch,
              commitSha,
              ref,
              kind,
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
            ref,
            kind,
            toolName,
            toolVersion,
            indexedAt,
            ratio
          )
      }

    val readySnapshotByIdForRepo: skunk.Query[(SnapshotId, RepoId), FullSnapshotRow] =
      sql"""SELECT r.id, r.ghe_org, r.ghe_name, r.clone_url, r.default_branch,
                   s.commit_sha, s.ref, s.kind, s.tool_name, s.tool_version, s.indexed_at, s.sentinel_ratio
              FROM snapshot s JOIN repo r ON r.id = s.repo_id
             WHERE s.id = ${Codecs.snapshotId}
               AND s.repo_id = ${Codecs.repoId}
               AND s.status = 'ready'"""
        .query(fullSnapshotDecoder)

    val visibleReadySnapshotByIdForRepo: skunk.Query[(SnapshotId, RepoId), FullSnapshotRow] =
      sql"""SELECT r.id, r.ghe_org, r.ghe_name, r.clone_url, r.default_branch,
                   s.commit_sha, s.ref, s.kind, s.tool_name, s.tool_version, s.indexed_at, s.sentinel_ratio
              FROM snapshot s JOIN repo r ON r.id = s.repo_id
             WHERE s.id = ${Codecs.snapshotId}
               AND s.repo_id = ${Codecs.repoId}
               AND s.status = 'ready'
               AND r.visibility <> 'private'"""
        .query(fullSnapshotDecoder)
  }
}
