package horizon.ingest

import java.time.Instant

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import skunk.*
import skunk.codec.all.*
import skunk.data.Completion
import skunk.implicits.*

import horizon.db.*
import horizon.scip.CrossBuild

/** A library as a Maven repository names it, without a version (ADR 0037).
  *
  * It is three things in Horizon, and this is where they are kept in step: the `package`
  * name indexed code's symbols carry (`maven/<group>/<artifact>`), the `repo` row its
  * snapshots hang off (`maven:<group>/<artifact>`), and the pair an admin approves.
  */
final case class MavenArtifact(groupId: String, artifactId: String) {

  def packageName: String = s"maven/$groupId/$artifactId"

  /** The `repo` row's owner. GHE allows no colon in an owner's name, so no GHE repository
    * and no upload GHE vouches for can be under one.
    */
  def repoOrg: String = MavenArtifact.OrgPrefix + groupId

  def repoName: String = artifactId

  def render: String = s"$groupId:$artifactId"

  /** The name this artifact's builds share (ADR 0052): `cats-core` for `cats-core_sjs1_3`.
    * `None` for an artifact that is nobody's build.
    */
  def base: Option[String] = CrossBuild.baseOf(artifactId)

  /** The row every version's snapshot belongs to: `internal`, so any signed-in person
    * reads it and nobody else does, with no default branch and no GHE id.
    */
  def repo: RepoCoordinates =
    RepoCoordinates(
      org = repoOrg,
      name = repoName,
      defaultBranch = "",
      visibility = Visibility.Internal,
      gheId = None
    )
}

object MavenArtifact {

  val OrgPrefix: String = "maven:"

  private val Id = "^[A-Za-z0-9_][A-Za-z0-9_.-]*$".r

  def isMavenOrg(org: String): Boolean = org.startsWith(OrgPrefix)

  /** Coordinates someone typed. What Maven Central accepts in an id, and nothing a path
    * or a URL would read as anything else.
    */
  def of(groupId: String, artifactId: String): Either[String, MavenArtifact] =
    if !Id.matches(groupId) then Left(s"not a Maven group id: $groupId")
    else if !Id.matches(artifactId) then Left(s"not a Maven artifact id: $artifactId")
    else Right(MavenArtifact(groupId, artifactId))

  /** `maven/<group>/<artifact>`, the shape scip-java gives a package it found in a jar. */
  def fromPackageName(name: String): Option[MavenArtifact] =
    name.split('/') match {
      case Array("maven", group, artifact) => of(group, artifact).toOption
      case _                               => None
    }

  /** The ref of one version's snapshot. A tag, as a repository's own release is. */
  def ref(version: String): String = s"refs/tags/$version"
}

/** One job an indexer holds: which version of which artifact, and until when. */
final case class ArtifactClaim(
    id: ArtifactClaimId,
    artifact: MavenArtifact,
    version: String,
    attempts: Int,
    leaseExpiresAt: Instant
)

/** How an indexer's attempt at a job ended, when not in an upload. */
enum ArtifactOutcome {

  /** Something that may not happen again: the network, a full disk. Back to the queue,
    * until the job has been tried [[ArtifactIndexing.MaxAttempts]] times.
    */
  case Retry

  /** It was tried and cannot be indexed as it is. */
  case Failed

  /** There is nothing to index it from. */
  case Unsupported
}

/** Where one version an admin is shown stands. */
enum ArtifactState {
  case NotApproved
  case Queued
  case Indexing
  case Ingesting
  case Failed
  case Unsupported
}

/** One version of a library indexed code uses and no snapshot provides. */
final case class UnindexedVersion(
    artifact: MavenArtifact,
    version: String,
    consumerRepos: Int,
    approvedBy: Option[String],
    state: ArtifactState,
    detail: Option[String]
)

final case class ArtifactApproval(artifact: MavenArtifact, approvedBy: String, approvedAt: Instant)

/** The queue between an admin's approval of a library and an indexer (ADR 0037).
  *
  * A job is one version of an approved artifact that indexed code uses and no `ready`
  * snapshot provides. Nobody files one: [[claim]] makes the missing ones before it picks,
  * so a version the code moves to later is indexed without anyone asking again. The
  * indexer is another process, reached over the API, so a claim is a lease and not a row
  * lock: it runs out, and the job is then anyone's.
  */
final class ArtifactIndexing private (session: Session[IO]) {

  def approve(artifact: MavenArtifact, by: String): IO[Unit] =
    session.execute(ArtifactStatements.approve)((artifact.groupId, artifact.artifactId, by)).void

  /** Withdraws the approval and what is still waiting on it. A job an indexer holds runs
    * to its end: its upload is refused nothing, since the approval covered it when it was
    * claimed. `false` if there was no approval.
    */
  def revoke(artifact: MavenArtifact): IO[Boolean] =
    session.transaction.use { _ =>
      session.execute(ArtifactStatements.dropQueued)(artifact.packageName) *>
        session
          .execute(ArtifactStatements.revoke)((artifact.groupId, artifact.artifactId))
          .map(changed)
    }

  def approvals: IO[List[ArtifactApproval]] =
    session.execute(ArtifactStatements.approvals)

  /** The approvals whose other builds have not been looked for yet (ADR 0052), oldest
    * first: what an indexer expands before it asks for work.
    */
  def unexpanded(limit: Int): IO[List[MavenArtifact]] =
    session.execute(ArtifactStatements.unexpanded)(limit)

  /** Records what the Maven repositories said of an approved artifact (ADR 0052): the name
    * its builds share, and the builds there are. Each is approved as the artifact was, by
    * whoever approved it, and none is expanded again. Returns how many approvals that
    * made; nothing, and 0, if the artifact is no longer approved.
    *
    * `base` is `None` for an artifact that is nobody's build, a Java library: it is then
    * only marked as asked about. A build is taken only if its name starts with the base,
    * as the artifact's own has to: the indexer says which artifacts exist, not which
    * libraries an admin meant.
    */
  def expand(artifact: MavenArtifact, base: Option[String], builds: List[String]): IO[Int] = {
    val named  = base.filter(ArtifactIndexing.isBuildOf(_, artifact.artifactId))
    val others = named.toList.flatMap { shared =>
      builds.distinct
        .filter(build => build != artifact.artifactId && ArtifactIndexing.isBuildOf(shared, build))
        .filter(build => MavenArtifact.of(artifact.groupId, build).isRight)
        .sorted
    }
    session.transaction.use { _ =>
      session
        .option(ArtifactStatements.markExpanded)((named, artifact.groupId, artifact.artifactId))
        .flatMap {
          case None     => IO.pure(0)
          case Some(by) =>
            others
              .traverse(build =>
                session
                  .execute(ArtifactStatements.approveBuild)(
                    (artifact.groupId, build, by, named, named)
                  )
                  .map(changed)
              )
              .map(_.count(identity))
        }
    }
  }

  /** The other approved builds of the library `artifact` is a build of (ADR 0052): the
    * approvals of its group that share its base name. None for an artifact with no base.
    */
  def otherBuilds(artifact: MavenArtifact): IO[List[MavenArtifact]] =
    session.execute(ArtifactStatements.otherBuilds)(
      (artifact.groupId, artifact.artifactId, artifact.groupId, artifact.artifactId)
    )

  /** Puts a job that ended back in the queue, with its attempts forgotten. `false` if
    * there is no such job or it has not ended.
    */
  def retry(artifact: MavenArtifact, version: String): IO[Boolean] =
    session.execute(ArtifactStatements.retry)((artifact.packageName, version)).map(changed)

  /** The oldest job an indexer could take, now `token`'s until the lease runs out.
    *
    * Before picking, the queue is brought in line with what is indexed: a job for every
    * unprovided version of an approved artifact, none for a version that has since been
    * provided, a new start for one whose snapshot the release GC dropped and that is used
    * again, and an end for one whose indexer went quiet too many times.
    */
  def claim(token: Long, lease: FiniteDuration): IO[Option[ArtifactClaim]] =
    session.transaction.use { _ =>
      session.execute(ArtifactStatements.dropProvided) *>
        session.execute(ArtifactStatements.enqueueApproved) *>
        session.execute(ArtifactStatements.requeueCollected) *>
        session.execute(ArtifactStatements.abandonSilent)(ArtifactIndexing.MaxAttempts) *>
        session.option(ArtifactStatements.claim)(
          (ArtifactIndexing.MaxAttempts, token, lease.toMillis / 1000.0)
        )
    }

  /** The claim, while it is `token`'s and its lease has not run out. */
  def held(claim: ArtifactClaimId, token: Long): IO[Option[ArtifactClaim]] =
    session.option(ArtifactStatements.held)((claim, token))

  /** Records the upload a held job made, before it is finalized. */
  def uploading(claim: ArtifactClaimId, token: Long, upload: UploadId): IO[Boolean] =
    session.execute(ArtifactStatements.uploading)((upload, claim, token)).map(changed)

  /** The upload a held job made, if it has made one. */
  def uploadOf(claim: ArtifactClaimId, token: Long): IO[Option[UploadId]] =
    session.option(ArtifactStatements.uploadOf)((claim, token)).map(_.flatten)

  /** The indexer's part is done: the job's upload is in the ingest queue. */
  def uploaded(claim: ArtifactClaimId, token: Long): IO[Boolean] =
    session.execute(ArtifactStatements.uploaded)((claim, token)).map(changed)

  /** A held job ended without an upload. On [[ArtifactOutcome.Retry]], the job waits for
    * exponential backoff based on `retryBackoff` before it can be claimed again so a brief
    * outage does not burn all attempts in a tight loop.
    */
  def giveUp(
      claim: ArtifactClaimId,
      token: Long,
      outcome: ArtifactOutcome,
      detail: String,
      retryBackoff: FiniteDuration = ArtifactIndexing.RetryBackoff
  ): IO[Boolean] = {
    val status = outcome match {
      case ArtifactOutcome.Retry       => ArtifactJobStatus.Queued
      case ArtifactOutcome.Failed      => ArtifactJobStatus.Failed
      case ArtifactOutcome.Unsupported => ArtifactJobStatus.Unsupported
    }
    val backoffSeconds = math.max(0.0, retryBackoff.toMillis.toDouble / 1000.0)
    session
      .execute(ArtifactStatements.giveUp)(
        (
          status,
          ArtifactIndexing.MaxAttempts,
          backoffSeconds,
          detail.take(ArtifactIndexing.MaxDetail),
          claim,
          token
        )
      )
      .map(changed)
  }

  /** Every version of a Maven library that a `ready` snapshot uses and none provides, the
    * most used first. Across all repositories, whoever could read them: this is an
    * admin's view, and what it names of a private repository is which libraries it uses.
    */
  def unindexed(nameContains: Option[String]): IO[List[UnindexedVersion]] =
    session
      .execute(ArtifactStatements.unindexed)(nameContains.map(ArtifactStatements.escapeLike))
      .map(_.flatMap(_.toVersion))

  private def changed(completion: Completion): Boolean = completion match {
    case Completion.Update(count) => count > 0
    case Completion.Delete(count) => count > 0
    case Completion.Insert(count) => count > 0
    case _                        => false
  }
}

object ArtifactIndexing {

  /** How many times a job is claimed before it is given up on. */
  val MaxAttempts: Int = 3

  /** Base delay before a retried job can be claimed again (doubles per attempt). */
  val RetryBackoff: FiniteDuration = 1.minute

  /** An indexer's account of a failure is a compiler's output: kept, but not all of it. */
  val MaxDetail: Int = 4000

  def sql(session: Session[IO]): ArtifactIndexing = new ArtifactIndexing(session)

  /** Whether an artifact id could be a build of the library whose builds share `base`: the
    * base itself, or the base and a suffix after an underscore (`cats-core_sjs1_3`). What
    * the suffix may be is the indexer's to know; this is only what keeps an expansion
    * inside the name an admin approved.
    */
  def isBuildOf(base: String, artifactId: String): Boolean =
    base.nonEmpty && (artifactId == base || artifactId.startsWith(base + "_"))

  /** Where a version stands, from its approval, its job, and the ingest job its upload
    * became. Kept apart from the SQL so that every case is one line to read and to test.
    */
  def state(
      approved: Boolean,
      job: Option[ArtifactJobStatus],
      jobDetail: Option[String],
      ingest: Option[IngestOutcome],
      leaseExpired: Boolean = false,
      attempts: Int = 0
  ): (ArtifactState, Option[String]) =
    if !approved then (ArtifactState.NotApproved, None)
    else
      job match {
        case None | Some(ArtifactJobStatus.Queued)                                      => (ArtifactState.Queued, None)
        case Some(ArtifactJobStatus.Running) if leaseExpired && attempts >= MaxAttempts =>
          (ArtifactState.Failed, Some(silentFailureDetail(attempts)))
        case Some(ArtifactJobStatus.Running) if leaseExpired => (ArtifactState.Queued, None)
        case Some(ArtifactJobStatus.Running)                 => (ArtifactState.Indexing, None)
        case Some(ArtifactJobStatus.Failed)                  => (ArtifactState.Failed, jobDetail)
        case Some(ArtifactJobStatus.Unsupported)             => (ArtifactState.Unsupported, jobDetail)
        case Some(ArtifactJobStatus.Uploaded)                =>
          ingest match {
            case Some(IngestOutcome(JobStatus.Queued | JobStatus.Running, _, _)) =>
              (ArtifactState.Ingesting, None)
            case Some(IngestOutcome(JobStatus.Failed, error, _)) =>
              (ArtifactState.Failed, error.orElse(Some("its index could not be ingested")))
            case Some(IngestOutcome(JobStatus.Ready, _, true)) =>
              // The version is listed, so it is still unprovided: its snapshot is there
              // and defines nothing under these coordinates.
              (ArtifactState.Failed, Some(NothingUnderCoordinates))
            // Its snapshot was collected, or its upload is gone: the next claim requeues it.
            case Some(IngestOutcome(JobStatus.Ready, _, false)) | None =>
              (ArtifactState.Queued, None)
          }
      }

  def silentFailureDetail(attempts: Int): String =
    s"given up after $attempts attempts: each indexer that took it stopped answering"

  val NothingUnderCoordinates: String =
    "its index was ingested, but nothing in it is defined under these coordinates"
}

/** What became of the upload a job made: the ingest job's status and error, and whether
  * the snapshot it produced is still there.
  */
final case class IngestOutcome(status: JobStatus, error: Option[String], hasSnapshot: Boolean)

private final case class UnindexedRow(
    name: String,
    version: String,
    consumerRepos: Long,
    approvedBy: Option[String],
    job: Option[ArtifactJobStatus],
    jobDetail: Option[String],
    leaseExpired: Boolean,
    attempts: Int,
    ingest: Option[JobStatus],
    ingestError: Option[String],
    hasSnapshot: Boolean
) {
  def toVersion: Option[UnindexedVersion] =
    MavenArtifact.fromPackageName(name).map { artifact =>
      val (state, detail) = ArtifactIndexing.state(
        approved = approvedBy.isDefined,
        job = job,
        jobDetail = jobDetail,
        ingest = ingest.map(IngestOutcome(_, ingestError, hasSnapshot)),
        leaseExpired = leaseExpired,
        attempts = attempts
      )
      UnindexedVersion(artifact, version, consumerRepos.toInt, approvedBy, state, detail)
    }
}

private object ArtifactStatements {

  def escapeLike(raw: String): String =
    raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

  /** `p` names a `package` row: the artifact it is a version of is approved. */
  private val approved: Fragment[Void] =
    sql"""EXISTS (
            SELECT 1 FROM artifact_approval a
             WHERE p.name = 'maven/' || a.group_id || '/' || a.artifact_id
          )"""

  val approve: Command[(String, String, String)] =
    sql"""INSERT INTO artifact_approval (group_id, artifact_id, approved_by)
          VALUES ($text, $text, $text)
          ON CONFLICT (group_id, artifact_id) DO NOTHING""".command

  val revoke: Command[(String, String)] =
    sql"""DELETE FROM artifact_approval WHERE group_id = $text AND artifact_id = $text""".command

  val dropQueued: Command[String] =
    sql"""DELETE FROM artifact_index_job j
           USING package p
           WHERE p.id = j.package_id AND p.name = $text AND j.status = 'queued'""".command

  val approvals: Query[Void, ArtifactApproval] =
    sql"""SELECT group_id, artifact_id, approved_by, approved_at FROM artifact_approval
           ORDER BY group_id, artifact_id"""
      .query(text *: text *: text *: Codecs.instant)
      .map { case (group, artifact, by, at) =>
        ArtifactApproval(MavenArtifact(group, artifact), by, at)
      }

  val unexpanded: Query[Int, MavenArtifact] =
    sql"""SELECT group_id, artifact_id FROM artifact_approval
           WHERE expanded_at IS NULL
           ORDER BY approved_at, group_id, artifact_id
           LIMIT $int4""".query(text *: text).to[MavenArtifact]

  /** Answers who approved the artifact, so that its builds are approved by the same. */
  val markExpanded: Query[(Option[String], String, String), String] =
    sql"""UPDATE artifact_approval
             SET base_artifact_id = ${text.opt}, expanded_at = now()
           WHERE group_id = $text AND artifact_id = $text
       RETURNING approved_by""".query(text)

  /** A build approved with another. One an admin already approved keeps its approval, and
    * learns its base; it is asked about no more, since this expansion found its builds.
    */
  val approveBuild: Command[(String, String, String, Option[String], Option[String])] =
    sql"""INSERT INTO artifact_approval
            (group_id, artifact_id, approved_by, base_artifact_id, expanded_at)
          VALUES ($text, $text, $text, ${text.opt}, now())
          ON CONFLICT (group_id, artifact_id) DO UPDATE
            SET base_artifact_id = ${text.opt},
                expanded_at = COALESCE(artifact_approval.expanded_at, now())
          WHERE artifact_approval.base_artifact_id IS DISTINCT FROM EXCLUDED.base_artifact_id
             OR artifact_approval.expanded_at IS NULL""".command

  val otherBuilds: Query[(String, String, String, String), MavenArtifact] =
    sql"""SELECT other.group_id, other.artifact_id
            FROM artifact_approval mine
            JOIN artifact_approval other
              ON other.group_id = mine.group_id
             AND other.base_artifact_id = mine.base_artifact_id
           WHERE mine.group_id = $text AND mine.artifact_id = $text
             AND NOT (other.group_id = $text AND other.artifact_id = $text)
           ORDER BY other.artifact_id""".query(text *: text).to[MavenArtifact]

  val retry: Command[(String, String)] =
    sql"""UPDATE artifact_index_job j
             SET status = 'queued', attempts = 0, detail = NULL, upload_id = NULL,
                 next_attempt_at = now(), updated_at = now()
            FROM package p
           WHERE p.id = j.package_id AND p.name = $text AND p.version = $text
             AND (
               j.status IN ('failed', 'unsupported')
               OR (
                 j.status = 'uploaded'
                 AND j.package_id IN (SELECT package_id FROM unprovided_package)
                 AND NOT EXISTS (
                   SELECT 1 FROM ingest_job ij
                    WHERE ij.upload_id = j.upload_id
                      AND ij.status IN ('queued', 'running')
                 )
               )
             )""".command

  /** A waiting or lease-expired job for a version that has been provided since, or is no
    * longer used.
    */
  val dropProvided: Command[Void] =
    sql"""DELETE FROM artifact_index_job
           WHERE (status = 'queued' OR (status = 'running' AND lease_expires_at < now()))
             AND package_id NOT IN (SELECT package_id FROM unprovided_package)""".command

  val enqueueApproved: Command[Void] =
    sql"""INSERT INTO artifact_index_job (package_id, status)
          SELECT p.package_id, 'queued'
            FROM unprovided_package p
           WHERE $approved
          ON CONFLICT (package_id) DO NOTHING""".command

  /** An indexed version is unprovided again when the release GC dropped its snapshot for
    * want of a consumer, and code then went back to using it. The ingest job outlives the
    * snapshot with a null in its place, which is what tells this apart from an index that
    * was ingested and provides nothing, and that indexing again would not change.
    */
  val requeueCollected: Command[Void] =
    sql"""UPDATE artifact_index_job j
             SET status = 'queued', attempts = 0, detail = NULL, upload_id = NULL,
                 next_attempt_at = now(), updated_at = now()
           WHERE j.status = 'uploaded'
             AND j.package_id IN (SELECT package_id FROM unprovided_package)
             AND (
               j.upload_id IS NULL
               OR EXISTS (
                 SELECT 1 FROM ingest_job ij
                  WHERE ij.upload_id = j.upload_id
                    AND ij.status = 'ready' AND ij.snapshot_id IS NULL
               )
             )""".command

  val abandonSilent: Command[Int] =
    sql"""UPDATE artifact_index_job
             SET status = 'failed', claim_id = NULL, claimed_by = NULL, lease_expires_at = NULL,
                 upload_id = NULL,
                 detail = 'given up after ' || attempts
                          || ' attempts: each indexer that took it stopped answering',
                 updated_at = now()
           WHERE status = 'running' AND lease_expires_at < now() AND attempts >= $int4""".command

  private val claimDecoder: Decoder[ArtifactClaim] =
    (Codecs.artifactClaimId *: text *: text *: int4 *: Codecs.instant).emap {
      case (id, name, version, attempts, lease) =>
        MavenArtifact
          .fromPackageName(name)
          .toRight(s"not a Maven package: $name")
          .map(ArtifactClaim(id, _, version, attempts, lease))
    }

  /** One statement, as `IngestJobs.claim` is, so that two indexers asking at once cannot
    * both be given the job. A `running` job whose lease ran out is taken like a queued one.
    */
  val claim: Query[(Int, Long, Double), ArtifactClaim] =
    sql"""WITH next AS (
            SELECT j.package_id
              FROM artifact_index_job j
              JOIN package p ON p.id = j.package_id
             WHERE ((j.status = 'queued' AND j.next_attempt_at <= now())
                    OR (j.status = 'running' AND j.lease_expires_at < now()))
               AND j.attempts < $int4
               AND j.package_id IN (SELECT package_id FROM unprovided_package)
               AND $approved
             ORDER BY j.next_attempt_at, j.created_at, j.package_id
             FOR UPDATE OF j SKIP LOCKED
             LIMIT 1
          )
          UPDATE artifact_index_job j
             SET status = 'running', attempts = j.attempts + 1, claim_id = gen_random_uuid(),
                 claimed_by = $int8, lease_expires_at = now() + make_interval(secs => $float8),
                 upload_id = NULL, detail = NULL, updated_at = now()
            FROM next
            JOIN package p ON p.id = next.package_id
           WHERE j.package_id = next.package_id
          RETURNING j.claim_id, p.name, p.version, j.attempts, j.lease_expires_at"""
      .query(claimDecoder)

  /** The job, while this claim is the one on it and has time left. */
  private val stillHeld: Fragment[(ArtifactClaimId, Long)] =
    sql"""j.claim_id = ${Codecs.artifactClaimId} AND j.claimed_by = $int8
           AND j.status = 'running' AND j.lease_expires_at > now()"""

  val held: Query[(ArtifactClaimId, Long), ArtifactClaim] =
    sql"""SELECT j.claim_id, p.name, p.version, j.attempts, j.lease_expires_at
            FROM artifact_index_job j
            JOIN package p ON p.id = j.package_id
           WHERE $stillHeld""".query(claimDecoder)

  val uploading: Command[(UploadId, ArtifactClaimId, Long)] =
    sql"""UPDATE artifact_index_job j
             SET upload_id = ${Codecs.uploadId}, updated_at = now()
           WHERE $stillHeld""".command
      .contramap[(UploadId, ArtifactClaimId, Long)] { case (upload, claim, token) =>
        (upload, (claim, token))
      }

  val uploadOf: Query[(ArtifactClaimId, Long), Option[UploadId]] =
    sql"""SELECT j.upload_id FROM artifact_index_job j WHERE $stillHeld"""
      .query(Codecs.uploadId.opt)

  val uploaded: Command[(ArtifactClaimId, Long)] =
    sql"""UPDATE artifact_index_job j
             SET status = 'uploaded', claim_id = NULL, claimed_by = NULL,
                 lease_expires_at = NULL, updated_at = now()
           WHERE $stillHeld""".command

  /** A retry that has used up its attempts ends as a failure instead; otherwise it waits
    * for exponential backoff before the next claim.
    */
  val giveUp: Command[(ArtifactJobStatus, Int, Double, String, ArtifactClaimId, Long)] =
    sql"""UPDATE artifact_index_job j
             SET status = CASE
                            WHEN ${Codecs.artifactJobStatus} = 'queued' AND j.attempts >= $int4
                              THEN 'failed'
                            ELSE ${Codecs.artifactJobStatus}
                          END,
                 next_attempt_at = CASE
                                     WHEN ${Codecs.artifactJobStatus} = 'queued' AND j.attempts < $int4
                                       THEN now() + make_interval(
                                              secs => $float8 * power(2, GREATEST(j.attempts - 1, 0))
                                            )
                                     ELSE now()
                                   END,
                 detail = $text, claim_id = NULL, claimed_by = NULL, lease_expires_at = NULL,
                 updated_at = now()
           WHERE $stillHeld""".command
      .contramap[(ArtifactJobStatus, Int, Double, String, ArtifactClaimId, Long)] {
        case (status, max, backoffSeconds, detail, claim, token) =>
          (status, max, status, status, max, backoffSeconds, detail, (claim, token))
      }

  private val unindexedDecoder: Decoder[UnindexedRow] =
    (text *: text *: int8 *: text.opt *: Codecs.artifactJobStatus.opt *: text.opt *: bool *:
      int4 *: Codecs.jobStatus.opt *: text.opt *: bool).to[UnindexedRow]

  val unindexed: Query[Option[String], UnindexedRow] =
    sql"""SELECT u.name, u.version, u.consumer_repos, a.approved_by, j.status, j.detail,
                 COALESCE(j.lease_expires_at < now(), false), COALESCE(j.attempts, 0),
                 ij.status, ij.last_error, ij.snapshot_id IS NOT NULL
            FROM unprovided_package u
            LEFT JOIN artifact_approval a
                   ON u.name = 'maven/' || a.group_id || '/' || a.artifact_id
            LEFT JOIN artifact_index_job j ON j.package_id = u.package_id
            LEFT JOIN ingest_job ij ON ij.upload_id = j.upload_id
           WHERE u.name LIKE 'maven/%/%'
             AND u.name ILIKE '%' || COALESCE(${text.opt}, '') || '%' ESCAPE '\'
           ORDER BY u.consumer_repos DESC, u.name, u.version"""
      .query(unindexedDecoder)
}
