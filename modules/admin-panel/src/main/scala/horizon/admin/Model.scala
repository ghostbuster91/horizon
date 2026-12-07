package horizon.admin

import io.circe.Decoder

/** Where a version of a library stands on its way to being indexed: the API's
  * `ArtifactState`, by the names it sends.
  */
enum VersionState(val wireName: String, val label: String) {
  case NotApproved extends VersionState("NOT_APPROVED", "not approved")
  case Queued      extends VersionState("QUEUED", "queued")
  case Indexing    extends VersionState("INDEXING", "indexing")
  case Ingesting   extends VersionState("INGESTING", "ingesting")
  case Failed      extends VersionState("FAILED", "failed")
  case Unsupported extends VersionState("UNSUPPORTED", "unsupported")

  /** An admin can ask for another attempt (`retryArtifactIndex`). */
  def retriable: Boolean = this == Failed || this == Unsupported
}

object VersionState {
  given Decoder[VersionState] =
    Decoder[String].emap(name =>
      values.find(_.wireName == name).toRight(s"not an artifact state: $name")
    )
}

/** A library as Maven names it: what an approval is for. */
final case class Coordinates(groupId: String, artifactId: String) {
  def render: String = s"$groupId:$artifactId"
}

final case class Version(
    version: String,
    consumerRepos: Int,
    state: VersionState,
    detail: Option[String]
) derives Decoder

/** A library indexed code uses and nothing provides (`unindexedArtifacts`). */
final case class Library(
    coordinates: Coordinates,
    approved: Boolean,
    approvedBy: Option[String],
    consumerRepos: Int,
    versions: List[Version]
) {
  def failed: Boolean = versions.exists(_.state.retriable)
}

object Library {
  given Decoder[Library] = Decoder.instance { cursor =>
    for {
      groupId       <- cursor.get[String]("groupId")
      artifactId    <- cursor.get[String]("artifactId")
      approved      <- cursor.get[Boolean]("approved")
      approvedBy    <- cursor.get[Option[String]]("approvedBy")
      consumerRepos <- cursor.get[Int]("consumerRepos")
      versions      <- cursor.get[List[Version]]("versions")
    } yield Library(Coordinates(groupId, artifactId), approved, approvedBy, consumerRepos, versions)
  }
}

/** A standing approval (`approvedArtifacts`). `approvedAt` is the API's ISO-8601 instant. */
final case class Approval(coordinates: Coordinates, approvedBy: String, approvedAt: String)

object Approval {
  given Decoder[Approval] = Decoder.instance { cursor =>
    for {
      groupId    <- cursor.get[String]("groupId")
      artifactId <- cursor.get[String]("artifactId")
      approvedBy <- cursor.get[String]("approvedBy")
      approvedAt <- cursor.get[String]("approvedAt")
    } yield Approval(Coordinates(groupId, artifactId), approvedBy, approvedAt)
  }
}

/** Something fetched from the API: not yet, or its answer either way. */
enum Remote[+A] {
  case Loading
  case Loaded(value: A)
  case Failed(message: String)

  def toOption: Option[A] = this match {
    case Loaded(value) => Some(value)
    case _             => None
  }
}
