package horizon.api

import horizon.db.{JobStatus, SnapshotKind, Visibility}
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

enum GqlResolutionPrecision {
  case EXACT, APPROXIMATE
}

enum GqlReferenceScope {
  case DOCUMENT, REPOSITORY, ORGANIZATION, GLOBAL
}

enum GqlJobStatus {
  case QUEUED, RUNNING, READY, FAILED
}

object Mappings {

  def visibility(domain: Visibility): GqlVisibility = domain match {
    case Visibility.Public   => GqlVisibility.PUBLIC
    case Visibility.Internal => GqlVisibility.INTERNAL
    case Visibility.Private  => GqlVisibility.PRIVATE
  }

  def visibility(gql: GqlVisibility): Visibility = gql match {
    case GqlVisibility.PUBLIC   => Visibility.Public
    case GqlVisibility.INTERNAL => Visibility.Internal
    case GqlVisibility.PRIVATE  => Visibility.Private
  }

  def snapshotKind(gql: GqlSnapshotKind): SnapshotKind = gql match {
    case GqlSnapshotKind.BRANCH_HEAD => SnapshotKind.BranchHead
    case GqlSnapshotKind.RELEASE     => SnapshotKind.Release
  }

  def snapshotKind(domain: SnapshotKind): GqlSnapshotKind = domain match {
    case SnapshotKind.BranchHead => GqlSnapshotKind.BRANCH_HEAD
    case SnapshotKind.Release    => GqlSnapshotKind.RELEASE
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
