package horizon.api

import java.time.Instant
import java.util.UUID

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import skunk.codec.all.*
import skunk.implicits.*
import zio.ZIO
import zio.query.ZQuery

import horizon.auth.{
  AuthenticatedSession,
  DelegationError,
  GheRepository,
  OidcBindingError,
  OidcClaims,
  SyncRepository,
  UploadTokens
}
import horizon.db.*
import horizon.ingest.{
  IndexUploads,
  MavenArtifact,
  PackageAlias,
  ReleaseClaim,
  ReleaseMarks,
  RepoCoordinates,
  ResolvedDependency,
  UploadRow
}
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
  * Three kinds of uploader may call `createIndexUpload` and `finalizeIndexUpload`, and each
  * brings its authorization, the repository's visibility (ADR 0018) and GHE's own id for
  * the repository (ADR 0023) from a source it cannot forge:
  *
  *   - a bearer that is a GHE Actions OIDC token for the repository *this mutation names*:
  *     the token's signed `repository_visibility` and `repository_id` claims. Its `sha`
  *     and `ref` claims also say which upload it is for, the commit and ref the job ran
  *     for (ADR 0025), and `ref_protected` what its snapshot may replace (ADR 0026);
  *   - a bearer that is a GHE Actions OIDC token for *another* repository of the same
  *     organization, a sync repository's (ADR 0029): GHE, asked as Horizon's sync App,
  *     says the App is installed on that repository and the job ran on its default branch.
  *     The upload's visibility and identity are what GHE answers Horizon's reader App, and
  *     its commit and ref are the job's word;
  *   - any other bearer, as a scoped `UploadTokens` secret (spec §5's "non-Actions runners"
  *     path): what GHE answers for `gheToken`, a GHE token the upload brings along, used
  *     once and never stored;
  *   - a signed-in human (`horizon login`), whom GHE lets push to the repository: GHE's
  *     answer to the same question, asked with their session's token.
  */
object IngestResolver {

  private val PresignTtl: FiniteDuration = 15.minutes

  /** How long an upload waits on GHE for a repository's visibility before it is refused. */
  private val GheTimeout: FiniteDuration = 10.seconds

  def createIndexUpload(
      args: CreateIndexUploadArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, IndexUpload] =
    ZQuery.fromZIO(ZIO.service[ViewerContext]).flatMap { viewer =>
      ZQuery.fromZIO(Bridge.task(create(viewer, args, env))(using env.resources.runner))
    }

  def finalizeIndexUpload(
      args: FinalizeIndexUploadArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, IngestJob] =
    ZQuery.fromZIO(ZIO.service[ViewerContext]).flatMap { viewer =>
      ZQuery.fromZIO(Bridge.task(finalize(viewer, args, env))(using env.resources.runner))
    }

  /** Whether the upload `args` describes would find its snapshot already there (ADR 0030),
    * asked by whoever could make that upload: the same authorization as
    * `createIndexUpload`, and nothing but a yes or a no back.
    */
  def isIndexed(
      args: IsIndexedArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Boolean] =
    ZQuery.fromZIO(ZIO.service[ViewerContext]).flatMap { viewer =>
      ZQuery.fromZIO(Bridge.task(indexed(viewer, args.input, env))(using env.resources.runner))
    }

  /** Marks the commit's snapshot as a tag's release (ADR 0050 decision 4), for a job that
    * could have uploaded that release, or the default branch's job for its own commit.
    */
  def markRelease(
      args: MarkReleaseArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Boolean] =
    ZQuery.fromZIO(ZIO.service[ViewerContext]).flatMap { viewer =>
      ZQuery.fromZIO(Bridge.task(mark(viewer, args.input, env))(using env.resources.runner))
    }

  def ingestJob(
      args: IngestJobArgs,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[IngestJob]] =
    ZQuery.fromZIO(ZIO.service[ViewerContext]).flatMap { viewer =>
      ZQuery.fromZIO(Bridge.task(loadJob(viewer, env, args.id))(using env.resources.runner))
    }

  private def create(
      viewer: ViewerContext,
      args: CreateIndexUploadArgs,
      env: Env
  ): IO[IndexUpload] = {
    val input   = args.input
    val uploads = IndexUploads.instance(env.resources.pool, env.resources.objects)
    for {
      _ <- validateCreateInput(input)
      // Authorize *before* touching the `repo` table (and without holding a DB session
      // across outbound GHE / JWKS HTTP calls): `upsertRepo` updates visibility on
      // conflict, so running it beforehand would let an unauthorized caller rewrite a
      // repo's visibility even when authorization rejects the request.
      described <- authorizeUpload(env, viewer.identity, UploadSubject.of(input))
      created   <- uploads.create(
                   RepoCoordinates(
                     org = input.repo.org,
                     name = input.repo.name,
                     defaultBranch = described.defaultBranch.getOrElse(input.repo.defaultBranch),
                     visibility = described.visibility,
                     gheId = Some(described.id)
                   ),
                   input.commitSha,
                   input.ref,
                   Mappings.snapshotKind(input.kind),
                   input.sizeBytes,
                   PresignTtl,
                   fromProtectedRef = described.fromProtectedRef,
                   dependencies = input.dependencies.map(
                     _.map(d =>
                       ResolvedDependency(d.name, d.version, d.scope.map(Mappings.dependencyScope))
                     ).toVector
                   ),
                   untrackedPaths = input.untrackedPaths.map(_.toVector),
                   tools = input.tools.toList.flatten
                     .map(tool => horizon.scip.index.ToolInfo(tool.name, tool.version))
                     .toVector,
                   aliases = input.packageAliases.toList.flatten.map(aliasOf).toVector
                 )
    } yield IndexUpload(
      created.id.value.toString,
      created.presigned.url,
      created.presigned.expiresAt
    )
  }

  private def aliasOf(input: PackageAliasInput): PackageAlias =
    PackageAlias(input.name, input.alias, (input.version, input.aliasVersion).tupled)

  val MaxUploadBytes: Long = 2L * 1024 * 1024 * 1024

  /** A registry's namespaces times the bundles that carry them, with room to spare. */
  val MaxPackageAliases: Int = 200_000

  /** A large monorepo's builds resolve a few thousand packages; this is far past that, and
    * keeps one request from staging an unbounded list.
    */
  val MaxDependencies: Int = 50_000

  /** One per index a job merged (ADR 0049): a handful, and a bound on one request's list. */
  val MaxTools: Int = 64

  /** Far past the generated sources of any one build, and a bound on one request's list. */
  val MaxUntrackedPaths: Int = 200_000

  /** A name or version that could never be a `package` row's: empty, the `.` sentinel
    * (notes §8) or a local package's name (ADR 0053), overlong, or carrying control
    * characters.
    */
  private def invalidCoordinate(value: String, maxLength: Int): Boolean =
    value.isEmpty || horizon.scip.PackageCoordinates.isLocal(value) ||
      value.length > maxLength || value.exists(_.isControl)

  private def validateCreateInput(input: CreateIndexUploadInput): IO[Unit] =
    for {
      _ <- IO.raiseWhen(input.sizeBytes <= 0)(GraphQLError("sizeBytes must be positive"))
      _ <- IO.raiseWhen(input.sizeBytes > MaxUploadBytes)(
             GraphQLError(s"sizeBytes exceeds maximum upload size ($MaxUploadBytes bytes)")
           )
      _ <- validateSubject(UploadSubject.of(input))
      _ <- input.tools.traverse_ { tools =>
             IO.raiseWhen(tools.size > MaxTools)(
               GraphQLError(s"tools lists more than $MaxTools indexers")
             ) *>
               tools
                 .find(t =>
                   invalidCoordinate(t.name, 128) || t.version.length > 128 ||
                     t.version.exists(_.isControl)
                 )
                 .traverse_(t => IO.raiseError(GraphQLError(s"invalid tool: ${t.name.take(80)}")))
           }
      _ <- input.dependencies.traverse_ { list =>
             IO.raiseWhen(list.size > MaxDependencies)(
               GraphQLError(s"dependencies lists more than $MaxDependencies packages")
             ) *>
               list
                 .find(d => invalidCoordinate(d.name, 512) || invalidCoordinate(d.version, 256))
                 .traverse_(d =>
                   IO.raiseError(
                     GraphQLError(s"invalid dependency: ${d.name.take(80)} ${d.version.take(40)}")
                   )
                 )
           }
      _ <- input.packageAliases.traverse_ { aliases =>
             IO.raiseWhen(aliases.size > MaxPackageAliases)(
               GraphQLError(s"packageAliases lists more than $MaxPackageAliases aliases")
             ) *>
               aliases
                 .find(a =>
                   invalidCoordinate(a.name, 512) || invalidCoordinate(a.alias, 512) ||
                     a.name == a.alias || a.version.isDefined != a.aliasVersion.isDefined ||
                     a.version.exists(invalidCoordinate(_, 256)) ||
                     a.aliasVersion.exists(invalidCoordinate(_, 256))
                 )
                 .traverse_(a =>
                   IO.raiseError(
                     GraphQLError(
                       s"invalid package alias: ${a.name.take(80)} ${a.alias.take(80)}. It " +
                         "names two different packages, and a copy gives both versions"
                     )
                   )
                 )
           }
      _ <- input.untrackedPaths.traverse_ { paths =>
             IO.raiseWhen(paths.size > MaxUntrackedPaths)(
               GraphQLError(s"untrackedPaths lists more than $MaxUntrackedPaths paths")
             ) *>
               paths
                 .find(path => path.isEmpty || path.length > 4096 || path.exists(_.isControl))
                 .traverse_(path =>
                   IO.raiseError(GraphQLError(s"invalid untracked path: ${path.take(80)}"))
                 )
           }
    } yield ()

  private def validateSubject(subject: UploadSubject): IO[Unit] =
    for {
      _ <- IO.raiseUnless(
             horizon.auth.GheRepositoryLookup.isValidSegment(subject.org) &&
               horizon.auth.GheRepositoryLookup.isValidSegment(subject.name)
           )(GraphQLError("invalid repository org or name"))
      _ <- subject.gheToken match {
             case Some(token) if token.isEmpty || token.exists(c => c <= 0x20 || c == 0x7f) =>
               IO.raiseError(GraphQLError("invalid gheToken"))
             case _ => IO.unit
           }
    } yield ()

  /** What an upload says of itself that decides who may make it: `createIndexUpload`'s
    * input, and `isIndexed`'s, which is the same less its size.
    */
  private final case class UploadSubject(
      org: String,
      name: String,
      commitSha: String,
      ref: String,
      kind: SnapshotKind,
      gheToken: Option[String]
  )

  private object UploadSubject {
    def of(input: CreateIndexUploadInput): UploadSubject =
      UploadSubject(
        input.repo.org,
        input.repo.name,
        input.commitSha,
        input.ref,
        Mappings.snapshotKind(input.kind),
        input.gheToken
      )

    def of(input: IsIndexedInput): UploadSubject =
      UploadSubject(
        input.repo.owner,
        input.repo.name,
        input.commitSha,
        input.ref,
        Mappings.snapshotKind(input.kind),
        input.gheToken
      )
  }

  /** ADR 0030. Authorized as the upload would be, before the database is read, so that
    * the answer says nothing to anyone who could not have made the upload. The repository
    * is the one the authorization found, by GHE's id, or by name for a row no upload has
    * given one.
    */
  private def indexed(viewer: ViewerContext, input: IsIndexedInput, env: Env): IO[Boolean] = {
    val subject = UploadSubject.of(input)
    for {
      _         <- validateSubject(subject)
      described <- authorizeUpload(env, viewer.identity, subject)
      found     <- env.resources.pool.use(
                 _.unique(Statements.isIndexed)(
                   (
                     described.id,
                     subject.org,
                     subject.name,
                     subject.commitSha,
                     subject.ref,
                     subject.kind,
                     subject.kind,
                     subject.ref
                   )
                 )
               )
    } yield found
  }

  /** A release publishes a handful of packages, a registry a few thousand. */
  val MaxPublishedPackages: Int = 50_000

  /** What the release publishes: `packages` or `version`, one of them and not both. An
    * empty list is refused, since nothing would have been checked.
    */
  private def releaseClaim(input: MarkReleaseInput): IO[ReleaseClaim] =
    (input.packages, input.version) match {
      case (Some(packages), None) =>
        IO.raiseWhen(packages.isEmpty)(
          GraphQLError("packages is empty: a release is marked by what it publishes")
        ) *>
          IO.raiseWhen(packages.size > MaxPublishedPackages)(
            GraphQLError(s"packages lists more than $MaxPublishedPackages packages")
          ) *>
          packages
            .find(p => invalidCoordinate(p.name, 512) || invalidCoordinate(p.version, 256))
            .traverse_(p =>
              IO.raiseError(
                GraphQLError(s"invalid package: ${p.name.take(80)} ${p.version.take(40)}")
              )
            )
            .as(ReleaseClaim.Packages(packages.map(p => (p.name, p.version))))
      case (None, Some(version)) =>
        IO.raiseWhen(invalidCoordinate(version, 256))(GraphQLError("invalid version"))
          .as(ReleaseClaim.Version(version))
      case _ =>
        IO.raiseError(GraphQLError("give the release's packages, or its one version, not both"))
    }

  /** ADR 0050 decision 4. Two callers may ask, and each is authorized as an upload it
    * could make, before the database is read:
    *
    *   - the tag's job, exactly as the release's upload would be. It may mark any branch's
    *     head at the commit;
    *   - the default branch's job, as the upload of `refs/heads/<default_branch>` at that
    *     commit would be. Its token names the branch and nothing of a tag (ADR 0025), so
    *     the tag is the job's word, and the snapshot it marks has to be the default
    *     branch's head. No other branch may mark: its head is not read across
    *     repositories, and a mark would make it so.
    *
    * So `ref` has to be a tag: a branch's job naming its own branch would otherwise pass
    * for the first caller. The default branch is the row's, not the caller's word.
    */
  private def mark(viewer: ViewerContext, input: MarkReleaseInput, env: Env): IO[Boolean] = {
    val asTag = UploadSubject(
      input.repo.owner,
      input.repo.name,
      input.commitSha,
      input.ref,
      SnapshotKind.Release,
      input.gheToken
    )
    for {
      _ <- validateSubject(asTag)
      _ <- IO.raiseUnless(input.ref.startsWith("refs/tags/"))(
             GraphQLError(s"markRelease names the release's tag as ref, got ${input.ref.take(80)}")
           )
      claim      <- releaseClaim(input)
      authorized <- authorizeUpload(env, viewer.identity, asTag).attempt.flatMap {
                      case Right(described) => IO.pure((described, false))
                      case Left(refused)    =>
                        env.resources.pool
                          .use(_.option(Statements.defaultBranch)((asTag.org, asTag.name)))
                          .flatMap {
                            case None         => IO.raiseError(refused)
                            case Some(branch) =>
                              val asDefault = asTag.copy(
                                ref = s"refs/heads/$branch",
                                kind = SnapshotKind.BranchHead
                              )
                              authorizeUpload(env, viewer.identity, asDefault)
                                .map((_, true))
                                .adaptError { case _ => refused }
                          }
                    }
      (described, defaultBranchOnly) = authorized
      marked                        <- env.resources.pool.use { session =>
                  session
                    .option(Statements.repoOf)((described.id, asTag.org, asTag.name))
                    .flatMap {
                      case None       => IO.pure(false)
                      case Some(repo) =>
                        ReleaseMarks
                          .sql(session)
                          .mark(
                            repo,
                            asTag.commitSha.toLowerCase,
                            asTag.ref,
                            claim,
                            defaultBranchOnly
                          )
                    }
                }
    } yield marked
  }

  private val FinalizeUnauthorized: GraphQLError =
    GraphQLError("upload not found or not authorized")

  private def finalize(
      viewer: ViewerContext,
      args: FinalizeIndexUploadArgs,
      env: Env
  ): IO[IngestJob] = {
    val uploads = IndexUploads.instance(env.resources.pool, env.resources.objects)
    for {
      // Reject anonymous callers before looking up the upload id so unauthenticated
      // callers cannot probe whether a UUID exists.
      _        <- IO.raiseWhen(viewer.identity == RequestIdentity.Anonymous)(NoCredential)
      uploadId <- parseUploadId(args.uploadId)
      row      <- uploads.loadOption(uploadId).flatMap {
               case Some(found) => IO.pure(found)
               case None        => IO.raiseError(FinalizeUnauthorized)
             }
      expected = s"${row.repo.org}/${row.repo.name}"
      // A Maven artifact's upload is its indexer's to finalize, under its claim (ADR 0037).
      // No credential GHE vouches for reaches one.
      _ <- IO.raiseWhen(MavenArtifact.isMavenOrg(row.repo.org))(FinalizeUnauthorized)
      // Never leak the upload's owning repository name (or distinguish unknown upload
      // from unauthorized) when authorization fails.
      _ <- authorizeUploader(env, viewer.identity, row.repoId, expected, row.repo.gheId, Some(row))
             .adaptError { case _ => FinalizeUnauthorized }
      result <- uploads.finalize(uploadId)
      jobId  <- result match {
                 case Right(id)     => IO.pure(id)
                 case Left(failure) => IO.raiseError(GraphQLError(describe(failure)))
               }
      job    <- env.resources.pool.use(loadJobRow(_, jobId))
      result <- job match {
                  case Some(loaded) => IO.pure(toJob(loaded, env, viewer.identity))
                  case None         =>
                    IO.raiseError(GraphQLError("ingest job vanished immediately after creation"))
                }
    } yield result
  }

  /** What GHE says about the repository an upload names: which repository it is, by GHE's
    * own id, and how visible. And, of the upload itself, whether it comes from a job on a
    * ref GHE protects, which only an Actions token can say (ADR 0026).
    *
    * `defaultBranch` is GHE's too where the uploader asked GHE (an upload token, a human).
    * An Actions token has no claim for it, so it is `None` there and the upload's own
    * `defaultBranch` is recorded, on the job's word (ADR 0027).
    */
  private final case class Described(
      id: GheRepoId,
      visibility: Visibility,
      defaultBranch: Option[String],
      fromProtectedRef: Boolean = false
  )

  private def describedByGhe(repository: GheRepository): Described =
    Described(repository.id, repository.visibility, Some(repository.defaultBranch))

  /** Who may upload for the repository `subject` names, which repository that is and how
    * visible: each uploader's answer to all three comes from GHE, never from the mutation
    * (ADR 0018, 0023).
    */
  private def authorizeUpload(
      env: Env,
      identity: RequestIdentity,
      subject: UploadSubject
  ): IO[Described] = {
    val org          = subject.org
    val name         = subject.name
    val expectedRepo = s"$org/$name"
    identity match {
      case RequestIdentity.Bearer(token) =>
        env.resources.gheActionsOidc.verify(token).flatMap {
          case Right(claims) if !claims.repository.equalsIgnoreCase(expectedRepo) =>
            // Nor is a token GHE signed for another repository tried as an upload token.
            delegated(env, claims, org, name)
          case Right(claims) =>
            // A token GHE signed for this repository is not tried as an upload token when
            // it is for another commit or ref: it is not one.
            covered(expectedRepo, claims, subject.commitSha, subject.ref, subject.kind).as(
              Described(
                claims.repositoryId,
                claims.repositoryVisibility,
                defaultBranch = None,
                // Never a pull request's upload, whatever GHE says of its ref: its commit
                // is the one thing GHE does not vouch for.
                fromProtectedRef = claims.refProtected && !claims.pullRequest
              )
            )
          case Left(oidc) =>
            env.resources.pool
              .use { session =>
                session.option(Statements.findRepo)((org, name)).flatMap {
                  case Some((repoId, boundTo)) =>
                    verifyUploadToken(session, token, repoId, expectedRepo, oidc).as(boundTo)
                  case None =>
                    IO.raiseError(
                      GraphQLError(s"not authorized to upload for $expectedRepo (OIDC: $oidc)")
                    )
                }
              }
              .flatMap(boundTo =>
                describedWith(env, subject.gheToken, org, name)
                  .flatTap(sameRepository(expectedRepo, boundTo, _))
                  .map(describedByGhe)
              )
        }
      case RequestIdentity.Human(human) =>
        pushable(env, human, org, name).map(describedByGhe)
      case RequestIdentity.Anonymous => IO.raiseError(NoCredential)
    }
  }

  /** An upload for `input`'s repository by a job of another repository, which has to be its
    * organization's sync repository (ADR 0029). GHE answers Horizon's reader App which
    * repository the upload is for, how visible, and its default branch, since the token's
    * claims are about the sync repository. GHE's id for the upload's organization must be
    * the sync repository's. A `gheToken` the upload brings is not used: the job's GHE token
    * stays with the job.
    *
    * Never from a protected ref: `ref_protected` says whether GHE protects the sync
    * repository's branch, not anything about the upload's ref (ADR 0026).
    */
  private def delegated(
      env: Env,
      claims: OidcClaims,
      org: String,
      name: String
  ): IO[Described] = {
    val expectedRepo = s"$org/$name"
    for {
      sync   <- syncRepositoryOf(env, expectedRepo, org, claims)
      target <- describedToReader(env, org, name)
      _      <- refuseDelegation(expectedRepo, sync.covers(target))
    } yield describedByGhe(target)
  }

  /** The repository a sync repository's job uploads for, as GHE describes it to Horizon's
    * reader App, failing the upload when GHE has none to give (ADR 0018 item 5).
    */
  private def describedToReader(env: Env, org: String, name: String): IO[GheRepository] = {
    val expectedRepo = s"$org/$name"
    env.resources.syncRepositories
      .describe(org, name)
      .timeout(GheTimeout)
      .adaptError { case failure =>
        GraphQLError(s"could not ask GHE about $expectedRepo: ${failure.getMessage}")
      }
      .flatMap {
        case Some(repository) => IO.pure(repository)
        case None             =>
          IO.raiseError(
            GraphQLError(
              s"not authorized to upload for $expectedRepo: Horizon's reader App cannot see it. " +
                "An owner installs that App on all of the organization's repositories."
            )
          )
      }
  }

  /** The sync repository `claims` comes from, if GHE says it is one that may upload for
    * `org` (ADR 0029). What the token alone settles is checked before GHE is asked.
    */
  private def syncRepositoryOf(
      env: Env,
      expectedRepo: String,
      org: String,
      claims: OidcClaims
  ): IO[SyncRepository] =
    for {
      _           <- refuseDelegation(expectedRepo, claims.mayDelegate(org))
      designation <-
        env.resources.syncRepositories
          .designation(claims.owner, claims.repository.drop(claims.owner.length + 1))
          .timeout(GheTimeout)
          .adaptError { case failure =>
            GraphQLError(
              s"could not ask GHE whether ${claims.repository} is a sync repository: " +
                failure.getMessage
            )
          }
      sync <- refuseDelegation(expectedRepo, claims.delegatedBy(designation))
    } yield sync

  /** The refusal names the token's repository and ref, which the caller holds a token GHE
    * signed for, and nothing of the upload's repository but the name it sent.
    */
  private def refuseDelegation[A](
      expectedRepo: String,
      decision: Either[DelegationError, A]
  ): IO[A] =
    IO.fromEither(decision.left.map { failure =>
      val why = failure match {
        case DelegationError.OtherOrganization(token, upload) =>
          s"the Actions token is for $token, and $upload is not of its organization."
        case DelegationError.PullRequest(event) =>
          s"the Actions token is for another repository's $event job. Only a sync " +
            "repository's default branch uploads for other repositories."
        case DelegationError.NoApp =>
          "the Actions token is for another repository, and this Horizon has no GHE Apps, so " +
            "no repository uploads for another (HORIZON_GHE_SYNC_APP_ID)."
        case DelegationError.NotInstalled(repository) =>
          s"the Actions token is for $repository, which is not a sync repository: Horizon's " +
            "sync App is not installed on it."
        case DelegationError.AllRepositories(repository) =>
          s"the Actions token is for $repository, and Horizon's sync App is installed on all " +
            "of its organization's repositories. An owner installs it on the sync repository " +
            "only (\"Only select repositories\")."
        case DelegationError.OtherRepository(repository) =>
          s"the Actions token is for the repository that used to be named $repository."
        case DelegationError.NotDefaultBranch(ref, defaultBranch) =>
          s"the Actions token is for $ref, and only a sync repository's default branch " +
            s"(refs/heads/$defaultBranch) uploads for other repositories."
      }
      GraphQLError(s"not authorized to upload for $expectedRepo: $why")
    })

  /** An upload token is an operator's word that its holder may upload for one repository.
    * If GHE now serves a different repository under that one's name, the token does not
    * cover it: the name changed hands, the operator's decision did not (ADR 0023).
    */
  private def sameRepository(
      expectedRepo: String,
      boundTo: Option[GheRepoId],
      described: GheRepository
  ): IO[Unit] =
    IO.raiseWhen(boundTo.exists(_ != described.id))(
      GraphQLError(
        s"not authorized to upload for $expectedRepo: this upload token is for the repository " +
          "that used to have that name. Register the repository and issue a token for it."
      )
    )

  /** An Actions token covers the upload of the commit and ref its job ran for; a pull
    * request's, any commit on the pull request's ref (ADR 0025). The refusal names both
    * sides: the caller holds a token GHE signed for this repository, so neither is news to
    * it.
    */
  private def covered(
      expectedRepo: String,
      claims: OidcClaims,
      commitSha: String,
      ref: String,
      kind: SnapshotKind
  ): IO[Unit] =
    IO.fromEither(claims.covers(commitSha, ref, kind).left.map { failure =>
      val why = failure match {
        case OidcBindingError.CommitMismatch(token, upload) =>
          s"the Actions token is for commit $token and the upload names $upload. A job " +
            "uploads the commit it ran for (GITHUB_SHA)."
        case OidcBindingError.RefMismatch(token, upload) =>
          s"the Actions token is for $token and the upload names $upload. A job uploads " +
            "the ref it ran for (GITHUB_REF)."
        case OidcBindingError.PullRequestRelease(tokenRef) =>
          s"the Actions token is for a pull request ($tokenRef), whose job uploads a " +
            "branch_head snapshot, not a release."
      }
      GraphQLError(s"not authorized to upload for $expectedRepo: $why")
    })

  /** [[authorizeUpload]]'s authorization alone, for an upload that already has its repo:
    * the credential must be for the repository in that row, by GHE's id where the row has
    * one, so that a name changing hands does not pass a job on with it.
    *
    * `upload` is the upload being finalized. An Actions token must cover it as it had to
    * cover the upload's creation ([[covered]]), so a job on one branch cannot finalize what
    * a job on another created. Reading a job's progress names no upload and is not held to
    * that.
    */
  private def authorizeUploader(
      env: Env,
      identity: RequestIdentity,
      repoId: RepoId,
      expectedRepo: String,
      gheId: Option[GheRepoId],
      upload: Option[UploadRow]
  ): IO[Unit] = {
    def same(id: GheRepoId): IO[Unit] =
      IO.raiseWhen(gheId.exists(_ != id))(
        GraphQLError(s"not authorized for $expectedRepo: it is no longer that repository")
      )
    identity match {
      case RequestIdentity.Bearer(token) =>
        env.resources.gheActionsOidc.verify(token).flatMap {
          case Right(claims) if !claims.repository.equalsIgnoreCase(expectedRepo) =>
            // A sync repository's job (ADR 0029), held to nothing more than its creation:
            // the upload's commit and ref were the job's word then too.
            expectedRepo.split('/') match {
              case Array(org, _) => syncRepositoryOf(env, expectedRepo, org, claims).void
              case _             => IO.raiseError(GraphQLError(s"not a repository: $expectedRepo"))
            }
          case Right(claims) =>
            same(claims.repositoryId) *> upload
              .traverse_(row => covered(expectedRepo, claims, row.commitSha, row.ref, row.kind))
          case Left(oidc) =>
            env.resources.pool.use(verifyUploadToken(_, token, repoId, expectedRepo, oidc))
        }
      case RequestIdentity.Human(human) =>
        expectedRepo.split('/') match {
          case Array(org, name) => pushable(env, human, org, name).flatMap(r => same(r.id))
          case _                => IO.raiseError(GraphQLError(s"not a repository: $expectedRepo"))
        }
      case RequestIdentity.Anonymous => IO.raiseError(NoCredential)
    }
  }

  private val NoCredential: GraphQLError =
    GraphQLError(
      "uploads need a credential: a GHE Actions OIDC token, an upload token, or a `horizon login` session"
    )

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

  /** The repository as GHE describes it to a signed-in human, who may upload for it only
    * if GHE lets them push to it: reading it is not enough, or anyone who can read a
    * repository could replace its index.
    */
  private def pushable(
      env: Env,
      human: AuthenticatedSession,
      org: String,
      name: String
  ): IO[GheRepository] =
    described(env, human.accessToken, org, name).flatMap { repository =>
      IO.raiseUnless(repository.canPush)(
        GraphQLError(s"not authorized to upload for $org/$name: GHE does not let you push to it")
      ).as(repository)
    }

  /** An upload token's repository, as GHE describes it to `gheToken`. The token goes in
    * GHE's `Authorization` header and nowhere else: not stored, not logged, not in an
    * error.
    */
  private def describedWith(
      env: Env,
      gheToken: Option[String],
      org: String,
      name: String
  ): IO[GheRepository] =
    gheToken match {
      case Some(token) => described(env, token, org, name)
      case None        =>
        IO.raiseError(
          GraphQLError(
            s"an upload token needs a GHE token that can read $org/$name, for GHE to say how " +
              "visible it is (`horizon upload --ghe-token` or HORIZON_GHE_TOKEN)"
          )
        )
    }

  /** GHE's description of `org/name`, failing the upload when GHE has none to give: a
    * repository the token cannot see, a different repository (a rename GHE redirected), or
    * GHE unreachable. Every failure denies; none falls back to a guessed visibility.
    */
  private def described(
      env: Env,
      accessToken: String,
      org: String,
      name: String
  ): IO[GheRepository] = {
    val expectedRepo = s"$org/$name"
    env.resources.gheRepositories
      .describe(accessToken, org, name)
      .timeout(GheTimeout)
      .adaptError {
        case failure if !failure.isInstanceOf[GraphQLError] =>
          GraphQLError(s"could not ask GHE about $expectedRepo: ${failure.getMessage}")
      }
      .flatMap {
        case Some(repository) if repository.fullName.equalsIgnoreCase(expectedRepo) =>
          IO.pure(repository)
        case Some(repository) =>
          IO.raiseError(
            GraphQLError(s"GHE describes $expectedRepo as ${repository.fullName}; upload for that")
          )
        case None =>
          IO.raiseError(GraphQLError(s"GHE does not show $expectedRepo to this token"))
      }
  }

  private def parseUploadId(raw: String): IO[UploadId] =
    IO(UploadId(UUID.fromString(raw))).adaptError { case _: IllegalArgumentException =>
      GraphQLError(s"not a valid upload id: $raw")
    }

  private[api] def describe(failure: horizon.ingest.FinalizeError): String = failure match {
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
      repoVisibility: Visibility,
      repoGheId: Option[GheRepoId]
  )

  private def loadJob(viewer: ViewerContext, env: Env, rawId: String): IO[Option[IngestJob]] =
    (viewer.identity, rawId.toLongOption) match {
      case (RequestIdentity.Anonymous, _) => IO.pure(None)
      case (_, None)                      => IO.pure(None)
      case (identity, Some(id))           =>
        env.resources.pool.use(loadJobRow(_, IngestJobId(id))).flatMap {
          case None      => IO.pure(None)
          case Some(row) =>
            identity match {
              case human: RequestIdentity.Human =>
                IO.pure(
                  Option.when(viewer.access.allows(row.repoId, row.repoVisibility))(
                    toJob(row, env, human)
                  )
                )
              case bearer: RequestIdentity.Bearer =>
                val expected = s"${row.repoOrg}/${row.repoName}"
                authorizeUploader(env, bearer, row.repoId, expected, row.repoGheId, None).attempt
                  .map {
                    case Right(_) => Some(toJob(row, env, bearer))
                    case Left(_)  => None
                  }
              case RequestIdentity.Anonymous => IO.pure(None)
            }
        }
    }

  private def loadJobRow(session: skunk.Session[IO], id: IngestJobId): IO[Option[JobRow]] =
    session.option(Statements.byId)(id)

  /** The job as `identity` may see it. Both callers have already decided that it may see the
    * job at all.
    *
    * A human who may read the job may read its repository, so gets the snapshot the job
    * produced. A bearer never does (ADR 0020): an upload credential says its holder may
    * replace a repository's index, not read it, and a snapshot leads to every file in it.
    * `horizon upload --wait` needs the job's progress and nothing else.
    */
  private def toJob(row: JobRow, env: Env, identity: RequestIdentity): IngestJob =
    IngestJob(
      id = row.id.value.toString,
      status = Mappings.jobStatus(row.status),
      snapshot = (identity, row.snapshotId) match {
        case (RequestIdentity.Human(_), Some(snapshotId)) => snapshotOf(snapshotId, row.repoId, env)
        case _                                            => ZQuery.succeed(Option.empty[Snapshot])
      },
      documentsIngested = row.documentsIngested,
      attempts = row.attempts,
      lastError = row.lastError,
      createdAt = row.createdAt,
      updatedAt = row.updatedAt
    )

  private def snapshotOf(
      id: SnapshotId,
      repoId: RepoId,
      env: Env
  ): ZQuery[ViewerContext, Throwable, Option[Snapshot]] =
    ZQuery.fromZIO(
      Bridge.task(fetchSnapshotById(env, id, repoId))(using env.resources.runner)
    )

  private final case class FullSnapshotRow(
      repoId: RepoId,
      repoOrg: String,
      repoName: String,
      defaultBranch: String,
      commitSha: String,
      ref: String,
      kind: SnapshotKind,
      releaseRef: Option[String],
      tools: List[ToolInfo],
      indexedAt: Option[Instant],
      sentinelRatio: Option[Double]
  )

  private def fetchSnapshotById(
      env: Env,
      id: SnapshotId,
      repoId: RepoId
  ): IO[Option[Snapshot]] =
    env.resources.pool
      .use(session => session.option(Statements.readySnapshotByIdForRepo)((id, repoId)))
      .map(_.map { row =>
        SnapshotResolver.build(
          SnapshotRow(
            id = id,
            repoId = row.repoId,
            repoOrg = row.repoOrg,
            repoName = row.repoName,
            commitSha = row.commitSha,
            ref = row.ref,
            kind = row.kind,
            releaseRef = row.releaseRef,
            tools = row.tools,
            indexedAt = row.indexedAt,
            sentinelRatio = row.sentinelRatio
          ),
          env
        )
      })

  private object Statements {

    /** The row an upload token is checked against, with the GHE repository it is, if an
      * upload has said.
      */
    /** A `ready` snapshot of exactly this upload: its repository and commit (the
      * snapshot's key, ADR 0049), and its ref and kind. Another ref's snapshot of the same
      * commit is not this upload's: a tag on an indexed commit still has its release to
      * upload, unless the commit's head already carries that tag's release (ADR 0050).
      */
    val isIndexed: skunk.Query[
      (GheRepoId, String, String, String, String, SnapshotKind, SnapshotKind, String),
      Boolean
    ] =
      sql"""SELECT EXISTS (
               SELECT 1
                 FROM snapshot s
                 JOIN repo r ON r.id = s.repo_id
                WHERE (r.ghe_repo_id = ${Codecs.gheRepoId}
                       OR (r.ghe_repo_id IS NULL
                           AND lower(r.ghe_org) = lower($text)
                           AND lower(r.ghe_name) = lower($text)))
                  AND lower(s.commit_sha) = lower($text)
                  AND ((s.ref = $text AND s.kind = ${Codecs.snapshotKind})
                       OR (${Codecs.snapshotKind} = 'release' AND s.release_ref = $text))
                  AND s.status = 'ready'
             )""".query(bool)

    /** The row GHE's id names, or the one of that name that no upload has given an id. */
    val repoOf: skunk.Query[(GheRepoId, String, String), RepoId] =
      sql"""SELECT r.id FROM repo r
             WHERE r.ghe_repo_id = ${Codecs.gheRepoId}
                OR (r.ghe_repo_id IS NULL
                    AND lower(r.ghe_org) = lower($text)
                    AND lower(r.ghe_name) = lower($text))
             ORDER BY r.ghe_repo_id IS NULL
             LIMIT 1""".query(Codecs.repoId)

    val defaultBranch: skunk.Query[(String, String), String] =
      sql"""SELECT default_branch FROM repo
             WHERE lower(ghe_org) = lower($text) AND lower(ghe_name) = lower($text)"""
        .query(text)

    val findRepo: skunk.Query[(String, String), (RepoId, Option[GheRepoId])] =
      sql"""SELECT id, ghe_repo_id FROM repo
             WHERE lower(ghe_org) = lower($text) AND lower(ghe_name) = lower($text)"""
        .query(Codecs.repoId *: Codecs.gheRepoId.opt)

    private val jobDecoder: skunk.Decoder[JobRow] =
      (Codecs.ingestJobId *: Codecs.jobStatus *: Codecs.snapshotId.opt *: int4 *: int4 *: text.opt *:
        Codecs.instant *: Codecs.instant *: Codecs.repoId *: text *: text *: Codecs.visibility *:
        Codecs.gheRepoId.opt)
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
                visibility,
                gheId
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
              visibility,
              gheId
            )
        }

    val byId: skunk.Query[IngestJobId, JobRow] =
      sql"""SELECT j.id, j.status, j.snapshot_id, j.documents_ingested, j.attempts, j.last_error,
                   j.created_at, j.updated_at, r.id, r.ghe_org, r.ghe_name, r.visibility,
                   r.ghe_repo_id
              FROM ingest_job j
              JOIN index_upload iu ON iu.id = j.upload_id
              JOIN repo r ON r.id = iu.repo_id
             WHERE j.id = ${Codecs.ingestJobId}"""
        .query(jobDecoder)

    private val fullSnapshotDecoder: skunk.Decoder[FullSnapshotRow] =
      (Codecs.repoId *: text *: text *: text *: text *: text *: Codecs.snapshotKind *:
        SnapshotColumns.decoder *: Codecs.instant.opt *: float8.opt).map {
        case (
              repoId,
              org,
              name,
              defaultBranch,
              commitSha,
              ref,
              kind,
              (releaseRef, tools),
              indexedAt,
              ratio
            ) =>
          FullSnapshotRow(
            repoId,
            org,
            name,
            defaultBranch,
            commitSha,
            ref,
            kind,
            releaseRef,
            tools,
            indexedAt,
            ratio
          )
      }

    val readySnapshotByIdForRepo: skunk.Query[(SnapshotId, RepoId), FullSnapshotRow] =
      sql"""SELECT r.id, r.ghe_org, r.ghe_name, r.default_branch,
                   s.commit_sha, s.ref, s.kind, #${SnapshotColumns.of("s")}, s.indexed_at,
                   s.sentinel_ratio
              FROM snapshot s JOIN repo r ON r.id = s.repo_id
             WHERE s.id = ${Codecs.snapshotId}
               AND s.repo_id = ${Codecs.repoId}
               AND s.status = 'ready'"""
        .query(fullSnapshotDecoder)
  }
}
