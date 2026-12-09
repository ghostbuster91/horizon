package horizon.ingest

import java.time.Instant
import java.util.UUID

import scala.concurrent.duration.FiniteDuration

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import skunk.*
import skunk.codec.all.*
import skunk.data.{Arr, Completion}
import skunk.implicits.*

import horizon.db.*
import horizon.objects.{ObjectKeys, ObjectStore, PresignedUpload, RawUploadRetention}
import horizon.scip.RepoId
import horizon.scip.index.ToolInfo

/** `createIndexUpload` and `finalizeIndexUpload` (spec §4, §6), minus the GraphQL
  * plumbing: the handshake that gets CI a presigned PUT, and the check that turns a
  * completed upload into an `ingest_job` a worker can claim.
  *
  * The upload id is generated here, in the application, rather than left to the schema's
  * own `DEFAULT gen_random_uuid()` — the object key is derived from it
  * ([[ObjectKeys.rawUpload]]), so the id has to exist before the row does.
  */
final class IndexUploads private (sessions: Resource[IO, Session[IO]], objects: ObjectStore[IO]) {

  /** Resolves or creates the repo, reserves an id, and hands back a presigned PUT.
    *
    * Retention is decided here, once, from `kind` (spec §3, §7): a `release` upload's key
    * goes under the permanent prefix because dropping it is a release-GC decision, never
    * the bucket lifecycle rule's; every other upload expires after
    * [[horizon.objects.S3Config.rawUploadRetentionDays]].
    *
    * `fromProtectedRef` is for the caller that has GHE's signed word for it, an Actions
    * token's `ref_protected` (ADR 0026). Everyone else leaves it `false`.
    *
    * `dependencies` is the build's resolved dependency list (ADR 0036), `None` when the
    * upload sent none. It is staged in the transaction that creates the upload row, so a
    * worker finds a list whole or not at all.
    *
    * `untrackedPaths` is the indexed files git does not track at the commit (ADR 0046),
    * `None` when not known; staged on the row itself, for the same reason.
    *
    * `tools` is what made the index, each index `horizon upload` merged into it (ADR
    * 0049); empty for an upload that did not say, whose snapshot is then described by its
    * index's own metadata.
    *
    * `aliases` is what the upload states about package names that are one package (ADR
    * 0051), staged like the dependency list.
    */
  def create(
      repo: RepoCoordinates,
      commitSha: String,
      ref: String,
      kind: SnapshotKind,
      sizeBytes: Long,
      ttl: FiniteDuration,
      fromProtectedRef: Boolean = false,
      dependencies: Option[Vector[ResolvedDependency]] = None,
      untrackedPaths: Option[Vector[String]] = None,
      tools: Vector[ToolInfo] = Vector.empty,
      aliases: Vector[PackageAlias] = Vector.empty
  ): IO[CreatedUpload] =
    for {
      id       <- IO(UploadId(UUID.randomUUID()))
      retention =
        if kind == SnapshotKind.Release then RawUploadRetention.Permanent
        else RawUploadRetention.Expiring
      key        = ObjectKeys.rawUpload(retention, id.value)
      presigned <- objects.presignPut(key, ttl)
      _         <- sessions.use { session =>
             // `upsertRepo` is a transaction of its own (`RepoIdentity`), so it runs
             // first; the upload row and its list share the next one.
             SnapshotWriter.sql(session, objects).upsertRepo(repo).flatMap { repoId =>
               session.transaction.use { _ =>
                 for {
                   _ <- session.execute(IndexUploadsStatements.insert)(
                          (
                            id,
                            repoId,
                            commitSha,
                            ref,
                            kind,
                            sizeBytes,
                            key,
                            UploadState.AwaitingUpload,
                            presigned.expiresAt,
                            fromProtectedRef,
                            dependencies.isDefined,
                            untrackedPaths.map(paths => Arr.fromFoldable(paths.distinct))
                          )
                        )
                   _ <- dependencies.map(ResolvedDependency.merge).filter(_.nonEmpty).traverse_ {
                          list =>
                            session.execute(IndexUploadsStatements.insertDependencies)(
                              (
                                id,
                                Arr.fromFoldable(list.map(_.name)),
                                Arr.fromFoldable(list.map(_.version)),
                                Arr.fromFoldable(list.map(ResolvedDependency.scopeColumn))
                              )
                            )
                        }
                   _ <- IO.whenA(tools.nonEmpty)(
                          session
                            .execute(IndexUploadsStatements.insertTools)(
                              (
                                id,
                                Arr.fromFoldable(tools.map(_.name)),
                                Arr.fromFoldable(tools.map(_.version))
                              )
                            )
                            .void
                        )
                   stated = aliases.filter(_.wellFormed).distinct
                   _     <- IO.whenA(stated.nonEmpty)(
                          session
                            .execute(IndexUploadsStatements.insertAliases)(
                              (
                                id,
                                Arr.fromFoldable(stated.map(_.name)),
                                Arr.fromFoldable(stated.map(_.versions.fold("")(_._1))),
                                Arr.fromFoldable(stated.map(_.alias)),
                                Arr.fromFoldable(stated.map(_.versions.fold("")(_._2)))
                              )
                            )
                            .void
                        )
                 } yield ()
               }
             }
           }
    } yield CreatedUpload(id, presigned)

  /** Everything a worker needs to turn an upload into a `SnapshotRequest` (spec §4): the
    * repo it belongs to, joined in rather than looked up separately, because a worker
    * needs both and the join costs nothing extra.
    */
  def load(id: UploadId): IO[UploadRow] =
    sessions.use(_.unique(IndexUploadsStatements.loadForWorker)(id))

  /** The dependency list `create` staged for the upload (ADR 0036). Empty both for an
    * upload that sent an empty list and for one that sent none:
    * [[UploadRow.hasDependencyList]] tells the two apart.
    */
  def dependencies(id: UploadId): IO[Vector[ResolvedDependency]] =
    sessions.use(_.execute(IndexUploadsStatements.dependencies)(id)).map(_.toVector)

  /** The tools `create` staged for the upload (ADR 0049); empty when it named none. */
  def tools(id: UploadId): IO[Vector[ToolInfo]] =
    sessions.use(_.execute(IndexUploadsStatements.tools)(id)).map(_.toVector)

  /** The aliases and copies `create` staged for the upload (ADR 0051). */
  def aliases(id: UploadId): IO[Vector[PackageAlias]] =
    sessions.use(_.execute(IndexUploadsStatements.aliases)(id)).map(_.toVector)

  /** The indexed paths `create` staged as untracked (ADR 0046); `None` when the upload did
    * not know. Read apart from [[load]], which every finalize also runs, because the list
    * can be long and only the worker needs it.
    */
  def untrackedPaths(id: UploadId): IO[Option[Vector[String]]] =
    sessions
      .use(_.unique(IndexUploadsStatements.untrackedPaths)(id))
      .map(_.map(_.flattenTo(Vector)))

  /** Nullable variant for callers handling untrusted client-supplied upload ids. */
  def loadOption(id: UploadId): IO[Option[UploadRow]] =
    sessions.use(_.option(IndexUploadsStatements.loadForWorker)(id))

  /** The size check spec §6 describes: the signature covers `host` alone, so the one thing
    * that proves the upload is *complete* is a `stat` whose size agrees with what was
    * declared at `createIndexUpload` — which also catches a truncated upload.
    *
    * Idempotent on `uploadId`, because `finalizeIndexUpload` is itself idempotent under CI
    * retries (spec §4 item 5): finalizing an already-finalized upload returns the job that
    * exists rather than creating a second one.
    *
    * The `stat` — an S3 HEAD round trip — runs with no database session held, so a slow or
    * stalled call to object storage never holds a database connection or a row lock.
    * Nothing it reads needs transactional consistency with what follows: the actual
    * transition is the guarded `UPDATE` in [[markFinalized]] below, which only touches
    * rows still `awaiting_upload` and so is safe even if the state moved on (concurrent
    * finalize, abandonment) while the `stat` was in flight.
    */
  def finalize(id: UploadId): IO[Either[FinalizeError, IngestJobId]] =
    sessions
      .use { session =>
        session.option(IndexUploadsStatements.loadForFinalize)(id).flatMap {
          case None         => IO.pure(Left(Left(FinalizeError.UploadNotFound)))
          case Some(status) =>
            status.state match {
              case UploadState.Abandoned      => IO.pure(Left(Left(FinalizeError.AlreadyAbandoned)))
              case UploadState.Finalized      => reuse(session, id).map(Left(_))
              case UploadState.AwaitingUpload =>
                if status.expired then IO.pure(Left(Left(FinalizeError.Expired)))
                else IO.pure(Right(status))
            }
        }
      }
      .flatMap {
        case Left(done)    => IO.pure(done)
        case Right(status) => checkAndFinalize(id, status)
      }

  private def reuse(session: Session[IO], id: UploadId): IO[Either[FinalizeError, IngestJobId]] =
    session.unique(IndexUploadsStatements.selectJobIdByUpload)(id).map(Right(_))

  private def checkAndFinalize(
      id: UploadId,
      status: UploadStatusRow
  ): IO[Either[FinalizeError, IngestJobId]] =
    objects.stat(status.objectKey).flatMap {
      case None                                                 => IO.pure(Left(FinalizeError.NotUploaded))
      case Some(stored) if stored.sizeBytes != status.sizeBytes =>
        IO.pure(
          Left(FinalizeError.SizeMismatch(declared = status.sizeBytes, actual = stored.sizeBytes))
        )
      case Some(_) =>
        sessions.use { session =>
          session.transaction.use { _ =>
            session.execute(IndexUploadsStatements.markFinalized)(id).flatMap {
              case Completion.Update(rows) if rows > 0 => enqueue(session, id).map(Right(_))
              // Lost a race with a concurrent finalize (or abandonment): the guarded
              // `UPDATE` touched nothing, so re-read the row to tell "someone else already
              // finalized this — reuse their job" from "it was abandoned out from under us".
              case _ => reconcile(session, id)
            }
          }
        }
    }

  private def reconcile(
      session: Session[IO],
      id: UploadId
  ): IO[Either[FinalizeError, IngestJobId]] =
    session.unique(IndexUploadsStatements.loadForFinalize)(id).flatMap { status =>
      status.state match {
        case UploadState.Finalized      => reuse(session, id)
        case UploadState.Abandoned      => IO.pure(Left(FinalizeError.AlreadyAbandoned))
        case UploadState.AwaitingUpload => IO.pure(Left(FinalizeError.Expired))
      }
    }

  private def enqueue(session: Session[IO], id: UploadId): IO[IngestJobId] =
    session.option(IndexUploadsStatements.insertJob)(id).flatMap {
      case Some(jobId) => IO.pure(jobId)
      case None        => session.unique(IndexUploadsStatements.selectJobIdByUpload)(id)
    }
}

object IndexUploads {
  def instance(sessions: Resource[IO, Session[IO]], objects: ObjectStore[IO]): IndexUploads =
    new IndexUploads(sessions, objects)

  def sql(session: Session[IO], objects: ObjectStore[IO]): IndexUploads =
    instance(Resource.pure(session), objects)
}

final case class CreatedUpload(id: UploadId, presigned: PresignedUpload)

/** What a worker needs to run the job: the upload's own fields, plus the repo it names. */
final case class UploadRow(
    repoId: RepoId,
    repo: RepoCoordinates,
    commitSha: String,
    ref: String,
    kind: SnapshotKind,
    objectKey: String,
    /** GHE's word that the upload came from a job on a protected ref (ADR 0026). */
    fromProtectedRef: Boolean,
    /** Whether the upload sent a dependency list (ADR 0036), even an empty one. */
    hasDependencyList: Boolean
)

private final case class UploadStatusRow(
    state: UploadState,
    objectKey: String,
    sizeBytes: Long,
    expired: Boolean
)

/** Why `finalizeIndexUpload` could not produce a job. A closed set, because the GraphQL
  * layer (spec §6) turns each one into a specific user-facing answer rather than a bare
  * failure.
  */
enum FinalizeError {
  case UploadNotFound
  case AlreadyAbandoned
  case Expired
  case NotUploaded
  case SizeMismatch(declared: Long, actual: Long)
}

private object IndexUploadsStatements {

  private type InsertRow =
    (
        UploadId,
        RepoId,
        String,
        String,
        SnapshotKind,
        Long,
        String,
        UploadState,
        Instant,
        Boolean,
        Boolean,
        Option[Arr[String]]
    )

  private val insertEncoder: Encoder[InsertRow] =
    Codecs.uploadId *: Codecs.repoId *: text *: text *: Codecs.snapshotKind *: int8 *: text *:
      Codecs.uploadState *: Codecs.instant *: bool *: bool *: _text.opt

  val insert: Command[InsertRow] =
    sql"""INSERT INTO index_upload
            (id, repo_id, commit_sha, ref, kind, size_bytes, object_key, state, expires_at,
             from_protected_ref, has_dependency_list, untracked_paths)
          VALUES ($insertEncoder)""".command

  private val loadDecoder: Decoder[UploadRow] =
    (Codecs.repoId *: text *: text *: text *: Codecs.visibility *: Codecs.gheRepoId.opt *:
      text *: text *: Codecs.snapshotKind *: text *: bool *: bool).map {
      case (
            repoId,
            org,
            name,
            defaultBranch,
            visibility,
            gheId,
            commitSha,
            ref,
            kind,
            objectKey,
            fromProtectedRef,
            hasDependencyList
          ) =>
        UploadRow(
          repoId = repoId,
          repo = RepoCoordinates(org, name, defaultBranch, visibility, gheId),
          commitSha = commitSha,
          ref = ref,
          kind = kind,
          objectKey = objectKey,
          fromProtectedRef = fromProtectedRef,
          hasDependencyList = hasDependencyList
        )
    }

  val loadForWorker: Query[UploadId, UploadRow] =
    sql"""SELECT r.id, r.ghe_org, r.ghe_name, r.default_branch, r.visibility, r.ghe_repo_id,
                 iu.commit_sha, iu.ref, iu.kind, iu.object_key, iu.from_protected_ref,
                 iu.has_dependency_list
            FROM index_upload iu JOIN repo r ON r.id = iu.repo_id
           WHERE iu.id = ${Codecs.uploadId}""".query(loadDecoder)

  /** One statement however long the list: two parallel arrays, unnested. A list naming a
    * package twice keeps it once.
    */
  val insertDependencies: Command[(UploadId, Arr[String], Arr[String], Arr[String])] =
    sql"""INSERT INTO index_upload_dependency (upload_id, name, version, scope)
          SELECT ${Codecs.uploadId}, name, version, NULLIF(scope, '')
            FROM unnest(${_text}, ${_text}, ${_text}) AS d(name, version, scope)
          ON CONFLICT DO NOTHING""".command

  val dependencies: Query[UploadId, ResolvedDependency] =
    sql"""SELECT name, version, scope FROM index_upload_dependency
           WHERE upload_id = ${Codecs.uploadId}"""
      .query(text *: text *: Codecs.dependencyScope.opt)
      .map { case (name, version, scope) => ResolvedDependency(name, version, scope) }

  val insertTools: Command[(UploadId, Arr[String], Arr[String])] =
    sql"""INSERT INTO index_upload_tool (upload_id, name, version)
          SELECT ${Codecs.uploadId}, name, version
            FROM unnest(${_text}, ${_text}) AS t(name, version)
          ON CONFLICT DO NOTHING""".command

  val tools: Query[UploadId, ToolInfo] =
    sql"""SELECT name, version FROM index_upload_tool
           WHERE upload_id = ${Codecs.uploadId}
           ORDER BY name, version"""
      .query(text *: text)
      .map { case (name, version) => ToolInfo(name, version) }

  /** Four parallel arrays, a version `''` for none: Skunk's arrays carry no nulls. */
  val insertAliases: Command[(UploadId, Arr[String], Arr[String], Arr[String], Arr[String])] =
    sql"""INSERT INTO index_upload_alias (upload_id, name_a, version_a, name_b, version_b)
          SELECT ${Codecs.uploadId}, name_a, NULLIF(version_a, ''), name_b, NULLIF(version_b, '')
            FROM unnest(${_text}, ${_text}, ${_text}, ${_text})
                 AS a(name_a, version_a, name_b, version_b)
          ON CONFLICT DO NOTHING""".command

  val aliases: Query[UploadId, PackageAlias] =
    sql"""SELECT name_a, name_b, version_a, version_b FROM index_upload_alias
           WHERE upload_id = ${Codecs.uploadId}
           ORDER BY name_a, name_b, version_a, version_b"""
      .query(text *: text *: text.opt *: text.opt)
      .map { case (name, alias, version, aliasVersion) =>
        PackageAlias(name, alias, (version, aliasVersion).tupled)
      }

  val untrackedPaths: Query[UploadId, Option[Arr[String]]] =
    sql"""SELECT untracked_paths FROM index_upload
           WHERE id = ${Codecs.uploadId}""".query(_text.opt)

  private val statusDecoder: Decoder[UploadStatusRow] =
    (Codecs.uploadState *: text *: int8 *: bool).map {
      case (state, objectKey, sizeBytes, expired) =>
        UploadStatusRow(state, objectKey, sizeBytes, expired)
    }

  val loadForFinalize: Query[UploadId, UploadStatusRow] =
    sql"""SELECT state, object_key, size_bytes, expires_at < now()
            FROM index_upload WHERE id = ${Codecs.uploadId}""".query(statusDecoder)

  /** Guarded on the current state so a lost race with a concurrent finalize (or an
    * abandonment that landed first) is visible as zero rows affected, not a silent
    * overwrite of whatever the other caller decided.
    */
  val markFinalized: Command[UploadId] =
    sql"""UPDATE index_upload SET state = 'finalized', finalized_at = now()
           WHERE id = ${Codecs.uploadId} AND state = 'awaiting_upload'""".command

  /** One job per upload (spec §4 item 5): `DO NOTHING` on the row's own unique
    * `upload_id`, and the caller falls back to [[selectJobIdByUpload]] when this returns
    * nothing — which is exactly the race a concurrent CI retry can hit.
    */
  val insertJob: Query[UploadId, IngestJobId] =
    sql"""INSERT INTO ingest_job (upload_id, status) VALUES (${Codecs.uploadId}, 'queued')
          ON CONFLICT (upload_id) DO NOTHING
          RETURNING id""".query(Codecs.ingestJobId)

  val selectJobIdByUpload: Query[UploadId, IngestJobId] =
    sql"SELECT id FROM ingest_job WHERE upload_id = ${Codecs.uploadId}".query(Codecs.ingestJobId)
}
