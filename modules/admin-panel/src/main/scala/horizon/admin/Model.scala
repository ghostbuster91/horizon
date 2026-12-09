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

/** An artifact as Maven names it: what an approval is for. */
final case class Coordinates(groupId: String, artifactId: String) {
  def render: String = s"$groupId:$artifactId"
}

/** A library, whichever Scala version and platform it was built for (ADR 0052): its
  * group and the name its builds share (`cats-core` for `cats-core_3` and
  * `cats-core_sjs1_3`), or the artifact's own name where it has no other build. What a
  * line of either list is for.
  */
final case class LibraryName(groupId: String, name: String) {
  def render: String = s"$groupId:$name"
}

object LibraryName {

  /** `base` is the API's `baseArtifactId`: the panel reads no artifact id itself. */
  def of(coordinates: Coordinates, base: Option[String]): LibraryName =
    LibraryName(coordinates.groupId, base.getOrElse(coordinates.artifactId))

  /** What tells a build from the library's others: `_sjs1_3` of `cats-core_sjs1_3`. Empty
    * for an artifact that is the whole library.
    */
  def suffix(library: LibraryName, coordinates: Coordinates): String =
    coordinates.artifactId.stripPrefix(library.name)
}

final case class Version(
    version: String,
    consumerRepos: Int,
    state: VersionState,
    detail: Option[String]
) derives Decoder

/** An artifact indexed code uses and nothing provides (`unindexedArtifacts`): one build
  * of a library.
  */
final case class Library(
    coordinates: Coordinates,
    library: LibraryName,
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
      base          <- cursor.get[Option[String]]("baseArtifactId")
      approved      <- cursor.get[Boolean]("approved")
      approvedBy    <- cursor.get[Option[String]]("approvedBy")
      consumerRepos <- cursor.get[Int]("consumerRepos")
      versions      <- cursor.get[List[Version]]("versions")
    } yield {
      val coordinates = Coordinates(groupId, artifactId)
      Library(
        coordinates,
        LibraryName.of(coordinates, base),
        approved,
        approvedBy,
        consumerRepos,
        versions
      )
    }
  }
}

/** The builds of one library that the list holds, as one line of it. */
final case class LibraryBuilds(library: LibraryName, builds: List[Library]) {

  /** Its most used build's count: the builds' consumers are mostly the same repositories. */
  def consumerRepos: Int = builds.map(_.consumerRepos).maxOption.getOrElse(0)

  def unapproved: List[Coordinates] = builds.filterNot(_.approved).map(_.coordinates)

  def coordinates: List[Coordinates] = builds.map(_.coordinates)
}

object LibraryBuilds {

  /** One line per library, in the order its first build comes in, the builds in theirs. */
  def of(libraries: List[Library]): List[LibraryBuilds] = {
    val byName = libraries.groupBy(_.library)
    libraries.map(_.library).distinct.map(name => LibraryBuilds(name, byName(name)))
  }
}

/** A standing approval (`approvedArtifacts`), of one build of a library. `approvedAt` is
  * the API's ISO-8601 instant.
  */
final case class Approval(
    coordinates: Coordinates,
    library: LibraryName,
    approvedBy: String,
    approvedAt: String
)

object Approval {
  given Decoder[Approval] = Decoder.instance { cursor =>
    for {
      groupId    <- cursor.get[String]("groupId")
      artifactId <- cursor.get[String]("artifactId")
      base       <- cursor.get[Option[String]]("baseArtifactId")
      approvedBy <- cursor.get[String]("approvedBy")
      approvedAt <- cursor.get[String]("approvedAt")
    } yield {
      val coordinates = Coordinates(groupId, artifactId)
      Approval(coordinates, LibraryName.of(coordinates, base), approvedBy, approvedAt)
    }
  }
}

/** A library's standing approvals, as one line of the list: an approval of one build is
  * expanded to the others (ADR 0052), so a library has as many as it has builds.
  */
final case class LibraryApprovals(library: LibraryName, approvals: List[Approval]) {

  def coordinates: List[Coordinates] = approvals.map(_.coordinates)

  /** Whoever approved a build of it, each once. */
  def approvedBy: List[String] = approvals.map(_.approvedBy).distinct.sorted

  /** When the first of them was approved. */
  def since: String = approvals.map(_.approvedAt).minOption.getOrElse("")
}

object LibraryApprovals {

  /** One line per library, by name, its builds by theirs. */
  def of(approvals: List[Approval]): List[LibraryApprovals] =
    approvals
      .groupBy(_.library)
      .toList
      .sortBy((name, _) => name.render)
      .map((name, of) => LibraryApprovals(name, of.sortBy(_.coordinates.artifactId)))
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
