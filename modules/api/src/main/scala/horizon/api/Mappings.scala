package horizon.api

import horizon.db.{DependencyScope, JobStatus, SnapshotKind, Visibility}
import horizon.resolution.ResolutionPrecision

/** The GraphQL-facing enums of spec §6, kept separate from the ones the schema and the
  * resolution algorithm already have (`horizon.db.Visibility`, `horizon.db.SnapshotKind`,
  * `horizon.resolution.ResolutionPrecision`) for the same reason `SchemaVocabulary` keeps
  * `wireName` separate from the Scala case name: the GraphQL wire spelling
  * (`SCREAMING_SNAKE_CASE` enum values) is a vocabulary this module owns, and conflating it
  * with the SQL one would mean a column rename silently renaming a public API.
  */
enum GqlVisibility {
  case PUBLIC, INTERNAL, PRIVATE
}

enum GqlSnapshotKind {
  case BRANCH_HEAD, RELEASE
}

/** `horizon.db.DependencyScope` (ADR 0036), named for the schema as a persisted query
  * declares its variables.
  */
@caliban.schema.Annotations.GQLName("DependencyScope")
enum GqlDependencyScope {
  case COMPILE, RUNTIME, PROVIDED, TEST
}

enum GqlResolutionPrecision {
  case EXACT, APPROXIMATE
}

enum GqlReferenceScope {
  case DOCUMENT, REPOSITORY, ORGANIZATION, GLOBAL
}

enum GqlJobStatus {
  case QUEUED, RUNNING, READY, FAILED
}

/** Where a version of a library stands on its way to being indexed (ADR 0037). */
enum GqlArtifactState {
  case NOT_APPROVED, QUEUED, INDEXING, INGESTING, FAILED, UNSUPPORTED
}

/** How an indexer's attempt at an artifact ended, when not in an upload (ADR 0037). */
enum GqlArtifactOutcome {
  case RETRY, FAILED, UNSUPPORTED
}

object Mappings {

  def artifactState(domain: horizon.ingest.ArtifactState): GqlArtifactState = domain match {
    case horizon.ingest.ArtifactState.NotApproved => GqlArtifactState.NOT_APPROVED
    case horizon.ingest.ArtifactState.Queued      => GqlArtifactState.QUEUED
    case horizon.ingest.ArtifactState.Indexing    => GqlArtifactState.INDEXING
    case horizon.ingest.ArtifactState.Ingesting   => GqlArtifactState.INGESTING
    case horizon.ingest.ArtifactState.Failed      => GqlArtifactState.FAILED
    case horizon.ingest.ArtifactState.Unsupported => GqlArtifactState.UNSUPPORTED
  }

  def artifactOutcome(gql: GqlArtifactOutcome): horizon.ingest.ArtifactOutcome = gql match {
    case GqlArtifactOutcome.RETRY       => horizon.ingest.ArtifactOutcome.Retry
    case GqlArtifactOutcome.FAILED      => horizon.ingest.ArtifactOutcome.Failed
    case GqlArtifactOutcome.UNSUPPORTED => horizon.ingest.ArtifactOutcome.Unsupported
  }

  def visibility(domain: Visibility): GqlVisibility = domain match {
    case Visibility.Public   => GqlVisibility.PUBLIC
    case Visibility.Internal => GqlVisibility.INTERNAL
    case Visibility.Private  => GqlVisibility.PRIVATE
  }

  def snapshotKind(gql: GqlSnapshotKind): SnapshotKind = gql match {
    case GqlSnapshotKind.BRANCH_HEAD => SnapshotKind.BranchHead
    case GqlSnapshotKind.RELEASE     => SnapshotKind.Release
  }

  def snapshotKind(domain: SnapshotKind): GqlSnapshotKind = domain match {
    case SnapshotKind.BranchHead => GqlSnapshotKind.BRANCH_HEAD
    case SnapshotKind.Release    => GqlSnapshotKind.RELEASE
  }

  def dependencyScope(gql: GqlDependencyScope): DependencyScope = gql match {
    case GqlDependencyScope.COMPILE  => DependencyScope.Compile
    case GqlDependencyScope.RUNTIME  => DependencyScope.Runtime
    case GqlDependencyScope.PROVIDED => DependencyScope.Provided
    case GqlDependencyScope.TEST     => DependencyScope.Test
  }

  def dependencyScope(domain: DependencyScope): GqlDependencyScope = domain match {
    case DependencyScope.Compile  => GqlDependencyScope.COMPILE
    case DependencyScope.Runtime  => GqlDependencyScope.RUNTIME
    case DependencyScope.Provided => GqlDependencyScope.PROVIDED
    case DependencyScope.Test     => GqlDependencyScope.TEST
  }

  def resolutionPrecision(domain: ResolutionPrecision): GqlResolutionPrecision = domain match {
    case ResolutionPrecision.Exact       => GqlResolutionPrecision.EXACT
    case ResolutionPrecision.Approximate => GqlResolutionPrecision.APPROXIMATE
  }

  def jobStatus(domain: JobStatus): GqlJobStatus = domain match {
    case JobStatus.Queued  => GqlJobStatus.QUEUED
    case JobStatus.Running => GqlJobStatus.RUNNING
    case JobStatus.Ready   => GqlJobStatus.READY
    case JobStatus.Failed  => GqlJobStatus.FAILED
  }
}
