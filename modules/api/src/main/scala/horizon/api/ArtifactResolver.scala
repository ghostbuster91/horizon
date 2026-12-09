package horizon.api

import java.util.UUID

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import zio.ZIO
import zio.query.ZQuery

import horizon.auth.{AuthenticatedSession, UploadTokens}
import horizon.db.{ArtifactClaimId, SnapshotKind}
import horizon.ingest.{ArtifactClaim, ArtifactIndexing, IndexUploads, MavenArtifact, PackageAlias}

/** Libraries from a Maven repository (ADR 0037): the GraphQL face on
  * `horizon.ingest.ArtifactIndexing`, for the two parties that never meet.
  *
  * An **admin** is a signed-in person whose GHE login `HORIZON_ADMIN_LOGINS` names. They
  * see every library indexed code uses and nothing provides, across all repositories, and
  * say which may be indexed.
  *
  * An **artifact indexer** is a process holding an upload token of the `artifacts` scope.
  * It claims a job, and uploads or reports under that claim. What its upload is for (the
  * artifact's repository row, the version's tag, a release) is read off the claim, so the
  * token can put nothing anywhere else, and GHE is never asked: there is no repository
  * there for it to describe.
  */
object ArtifactResolver {

  /** How long an indexer has for one artifact before the job is anyone's again: resolving
    * it, indexing it and uploading the result. Minutes for a large library; this is for
    * the indexer that died, not the one that is slow.
    */
  val Lease: FiniteDuration = 30.minutes

  private val PresignTtl: FiniteDuration = 15.minutes

  private val DefaultArtifacts: Int = 100
  private val MaxArtifacts: Int     = 500

  private val CommitSha = "^([0-9a-f]{40}|[0-9a-f]{64})$".r

  // ---- an admin's ----

  def unindexed(
      args: UnindexedArtifactsArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, List[UnindexedArtifact]] =
    asAdmin(env) { _ =>
      val limit = args.first.getOrElse(DefaultArtifacts).max(1).min(MaxArtifacts)
      env.resources.pool
        .use(ArtifactIndexing.sql(_).unindexed(args.query.map(_.trim).filter(_.nonEmpty)))
        .map { versions =>
          // The rows come most used first, so an artifact's first row is its most used
          // version, and grouping in that order keeps the ranking.
          versions
            .groupBy(_.artifact)
            .toList
            .sortBy((artifact, of) => (-of.map(_.consumerRepos).max, artifact.render))
            .take(limit)
            .map { (artifact, of) =>
              UnindexedArtifact(
                groupId = artifact.groupId,
                artifactId = artifact.artifactId,
                baseArtifactId = artifact.base,
                approved = of.exists(_.approvedBy.isDefined),
                approvedBy = of.flatMap(_.approvedBy).headOption,
                consumerRepos = of.map(_.consumerRepos).max,
                versions = of.map(version =>
                  UnindexedArtifactVersion(
                    version.version,
                    version.consumerRepos,
                    Mappings.artifactState(version.state),
                    version.detail
                  )
                )
              )
            }
        }
    }

  def approved(env: Env): ZQuery[ViewerContext, Throwable, List[ApprovedArtifact]] =
    asAdmin(env) { _ =>
      env.resources.pool
        .use(ArtifactIndexing.sql(_).approvals)
        .map(
          _.map(approval =>
            ApprovedArtifact(
              approval.artifact.groupId,
              approval.artifact.artifactId,
              approval.artifact.base,
              approval.approvedBy,
              approval.approvedAt
            )
          )
        )
    }

  /** A standing approval: every version indexed code uses, now and later. `true` always;
    * approving twice changes nothing, and the first admin's name stays on it.
    */
  def approve(args: ArtifactArgs, env: Env): ZQuery[ViewerContext, Throwable, Boolean] =
    asAdmin(env) { admin =>
      artifact(args.groupId, args.artifactId).flatMap { coordinates =>
        env.resources.pool
          .use(ArtifactIndexing.sql(_).approve(coordinates, admin.gheLogin))
          .as(true)
      }
    }

  /** `false` if it was not approved. What is already indexed stays. */
  def revoke(args: ArtifactArgs, env: Env): ZQuery[ViewerContext, Throwable, Boolean] =
    asAdmin(env) { _ =>
      artifact(args.groupId, args.artifactId).flatMap { coordinates =>
        env.resources.pool.use(ArtifactIndexing.sql(_).revoke(coordinates))
      }
    }

  /** `false` if that version has no job that ended. */
  def retry(args: ArtifactVersionArgs, env: Env): ZQuery[ViewerContext, Throwable, Boolean] =
    asAdmin(env) { _ =>
      artifact(args.groupId, args.artifactId).flatMap { coordinates =>
        env.resources.pool.use(ArtifactIndexing.sql(_).retry(coordinates, args.version))
      }
    }

  // ---- an indexer's ----

  /** The approvals an indexer has still to look for the other builds of (ADR 0052). An
    * admin approves one artifact and means the library: the indexer, which is what reads
    * the Maven repositories, finds the library's other builds, and they are approved
    * with it ([[expand]]).
    */
  def unexpanded(env: Env): ZQuery[ViewerContext, Throwable, List[UnexpandedArtifact]] =
    asIndexer(env) { _ =>
      env.resources.pool
        .use(ArtifactIndexing.sql(_).unexpanded(MaxUnexpanded))
        .map(_.map(artifact => UnexpandedArtifact(artifact.groupId, artifact.artifactId)))
    }

  /** How many approvals it made. The indexer says which artifacts its repositories have;
    * `ArtifactIndexing.expand` keeps them inside the name the admin approved.
    */
  def expand(
      args: ExpandArtifactApprovalArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Int] =
    asIndexer(env) { _ =>
      val input = args.input
      for {
        approved <- artifact(input.groupId, input.artifactId)
        _        <- IO.raiseWhen(input.builds.size > MaxBuilds)(
               GraphQLError(s"builds lists more than $MaxBuilds artifacts")
             )
        _    <- input.baseArtifactId.traverse_(base => artifact(input.groupId, base))
        _    <- input.builds.traverse_(artifact(input.groupId, _))
        made <- env.resources.pool.use(
                  ArtifactIndexing.sql(_).expand(approved, input.baseArtifactId, input.builds)
                )
      } yield made
    }

  /** Approvals handed to an indexer at a time, and builds one library may have: Scala
    * versions times platforms, with room to spare.
    */
  private val MaxUnexpanded: Int = 50
  private val MaxBuilds: Int     = 200

  /** `null` when nothing is waiting. */
  def claim(env: Env): ZQuery[ViewerContext, Throwable, Option[ArtifactIndexClaim]] =
    asIndexer(env) { token =>
      env.resources.pool.use(ArtifactIndexing.sql(_).claim(token, Lease)).map(_.map(toClaim))
    }

  def createUpload(
      args: CreateArtifactIndexUploadArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, IndexUpload] =
    asIndexer(env) { token =>
      val input   = args.input
      val uploads = IndexUploads.instance(env.resources.pool, env.resources.objects)
      for {
        _ <- IO.raiseWhen(input.sizeBytes <= 0)(GraphQLError("sizeBytes must be positive"))
        _ <- IO.raiseWhen(input.sizeBytes > IngestResolver.MaxUploadBytes)(
               GraphQLError(
                 s"sizeBytes exceeds maximum upload size (${IngestResolver.MaxUploadBytes} bytes)"
               )
             )
        _ <- IO.raiseUnless(CommitSha.matches(input.commitSha))(
               GraphQLError("commitSha must be 40 or 64 lowercase hex characters")
             )
        claimId <- claimId(input.claimId)
        held    <- holding(env, claimId, token)
        // The library's other approved builds are the same package under other names
        // (ADR 0051, 0052): `cats-core_3` and `cats-core_sjs1_3`. Stated with the upload,
        // so that their consumers' references and implementations are joined.
        builds  <- env.resources.pool.use(ArtifactIndexing.sql(_).otherBuilds(held.artifact))
        created <- uploads.create(
                     held.artifact.repo,
                     input.commitSha,
                     MavenArtifact.ref(held.version),
                     SnapshotKind.Release,
                     input.sizeBytes,
                     PresignTtl,
                     aliases = builds
                       .map(build => PackageAlias(held.artifact.packageName, build.packageName))
                       .toVector
                   )
        recorded <- env.resources.pool.use(
                      ArtifactIndexing.sql(_).uploading(claimId, token, created.id)
                    )
        // The lease ran out between the two statements. The upload row is left for the
        // abandoned-upload sweep, as any upload nobody finalizes is.
        _ <- IO.raiseUnless(recorded)(NotHeld)
      } yield IndexUpload(
        created.id.value.toString,
        created.presigned.url,
        created.presigned.expiresAt
      )
    }

  def finalizeUpload(
      args: FinalizeArtifactIndexUploadArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, ArtifactIndexUploaded] =
    asIndexer(env) { token =>
      val uploads = IndexUploads.instance(env.resources.pool, env.resources.objects)
      for {
        claimId <- claimId(args.claimId)
        upload  <- env.resources.pool.use(ArtifactIndexing.sql(_).uploadOf(claimId, token)).flatMap {
                    case Some(upload) => IO.pure(upload)
                    case None         =>
                      IO.raiseError(
                        GraphQLError(
                          "no upload was created under this claim, or its lease has run out"
                        )
                      )
                  }
        job <- uploads.finalize(upload).flatMap {
                 case Right(job)    => IO.pure(job)
                 case Left(failure) => IO.raiseError(GraphQLError(IngestResolver.describe(failure)))
               }
        // Not checked: if the lease ran out just now, the upload is in the ingest queue all
        // the same, and the indexer that takes the job over replaces its snapshot.
        _ <- env.resources.pool.use(ArtifactIndexing.sql(_).uploaded(claimId, token))
      } yield ArtifactIndexUploaded(job.value.toString)
    }

  /** `false` if the claim is no longer the caller's, and nothing was recorded. */
  def fail(args: FailArtifactIndexArgs, env: Env): ZQuery[ViewerContext, Throwable, Boolean] =
    asIndexer(env) { token =>
      claimId(args.input.claimId).flatMap { claim =>
        env.resources.pool.use(
          ArtifactIndexing
            .sql(_)
            .giveUp(claim, token, Mappings.artifactOutcome(args.input.outcome), args.input.detail)
        )
      }
    }

  // ---- who is asking ----

  private val NotAdmin: GraphQLError =
    GraphQLError("this is for an admin: a signed-in GHE login that HORIZON_ADMIN_LOGINS names")

  private val NotIndexer: GraphQLError =
    GraphQLError("this is for an artifact indexer: a token from `horizon token issue --artifacts`")

  private val NotHeld: GraphQLError =
    GraphQLError("no such claim, or its lease has run out")

  private def asAdmin[A](env: Env)(
      run: AuthenticatedSession => IO[A]
  ): ZQuery[ViewerContext, Throwable, A] =
    ZQuery.fromZIO(ZIO.service[ViewerContext]).flatMap { viewer =>
      val admin = viewer.identity match {
        case RequestIdentity.Human(session)
            if env.resources.admins.contains(session.gheLogin.toLowerCase) =>
          IO.pure(session)
        case _ => IO.raiseError(NotAdmin)
      }
      ZQuery.fromZIO(Bridge.task(admin.flatMap(run))(using env.resources.runner))
    }

  /** The token's id, once it has passed as a live artifact indexer's. A repository's
    * upload token and an Actions token are refused alike, with nothing said about which.
    */
  private def asIndexer[A](env: Env)(run: Long => IO[A]): ZQuery[ViewerContext, Throwable, A] =
    ZQuery.fromZIO(ZIO.service[ViewerContext]).flatMap { viewer =>
      val token = viewer.identity match {
        case RequestIdentity.Bearer(raw) =>
          env.resources.pool.use(UploadTokens.sql(_).verifyArtifactIndexer(raw)).flatMap {
            case Some(id) => IO.pure(id.value)
            case None     => IO.raiseError(NotIndexer)
          }
        case _ => IO.raiseError(NotIndexer)
      }
      ZQuery.fromZIO(Bridge.task(token.flatMap(run))(using env.resources.runner))
    }

  private def artifact(groupId: String, artifactId: String): IO[MavenArtifact] =
    MavenArtifact.of(groupId, artifactId).leftMap(GraphQLError(_)).liftTo[IO]

  private def claimId(raw: String): IO[ArtifactClaimId] =
    IO(ArtifactClaimId(UUID.fromString(raw))).adaptError { case _: IllegalArgumentException =>
      GraphQLError(s"not a valid claim id: $raw")
    }

  private def holding(env: Env, claim: ArtifactClaimId, token: Long): IO[ArtifactClaim] =
    env.resources.pool.use(ArtifactIndexing.sql(_).held(claim, token)).flatMap {
      case Some(held) => IO.pure(held)
      case None       => IO.raiseError(NotHeld)
    }

  private def toClaim(claim: ArtifactClaim): ArtifactIndexClaim =
    ArtifactIndexClaim(
      claimId = claim.id.value.toString,
      groupId = claim.artifact.groupId,
      artifactId = claim.artifact.artifactId,
      version = claim.version,
      attempt = claim.attempts,
      leaseExpiresAt = claim.leaseExpiresAt
    )
}
