package horizon.db

/** The enumerated columns of the schema, as types.
  *
  * The migration stores these as `text` with a CHECK rather than as Postgres enum types,
  * and these are the same strings — one spelling, used by the DDL, the Scala code and
  * (later) the GraphQL layer. [[SnapshotKind.wireName]] and friends are therefore
  * load-bearing: renaming a case without renaming the string is a migration, not a
  * refactor.
  *
  * Each companion spells out its own `fromWireName` rather than inheriting one from a
  * shared base. A base class whose constructor reads `values` off the subclass object
  * dereferences it before it exists, and the resulting `NullPointerException` surfaces as
  * an `ExceptionInInitializerError` from whatever first touched the enum — a long way from
  * the cause. Three one-line lookups over at most five values are cheaper than that risk,
  * and faster than the `Map` they replace.
  */
enum SnapshotKind(val wireName: String) {

  /** Full data: definitions, postings, occurrence blobs. Aggressively GC'd (spec §3). */
  case BranchHead extends SnapshotKind("branch_head")

  /** Definition-only and effectively immortal, because exact resolution targets immutable
    * releases (spec §2, §3).
    */
  case Release extends SnapshotKind("release")
}

object SnapshotKind {
  def fromWireName(value: String): Either[String, SnapshotKind] =
    values.find(_.wireName == value).toRight(WireNames.unknown(value, values.map(_.wireName)))
}

/** Where a snapshot is in its lifecycle. Reads only ever see [[SnapshotStatus.Ready]],
  * which is what makes ingest's visibility flip atomic (spec §4).
  */
enum SnapshotStatus(val wireName: String) {
  case Pending    extends SnapshotStatus("pending")
  case Ingesting  extends SnapshotStatus("ingesting")
  case Ready      extends SnapshotStatus("ready")
  case Superseded extends SnapshotStatus("superseded")
  case Failed     extends SnapshotStatus("failed")
}

object SnapshotStatus {
  def fromWireName(value: String): Either[String, SnapshotStatus] =
    values.find(_.wireName == value).toRight(WireNames.unknown(value, values.map(_.wireName)))
}

/** GHE repository visibility. `public` and `internal` short-circuit the per-user ACL check
  * entirely, which in an enterprise is most of the traffic (spec §5).
  */
enum Visibility(val wireName: String) {
  case Public   extends Visibility("public")
  case Internal extends Visibility("internal")
  case Private  extends Visibility("private")
}

object Visibility {
  def fromWireName(value: String): Either[String, Visibility] =
    values.find(_.wireName == value).toRight(WireNames.unknown(value, values.map(_.wireName)))
}

/** An `index_upload` row's lifecycle (spec §6): awaiting the CI client's presigned PUT,
  * finalized once `finalizeIndexUpload` has stat-checked it, or abandoned (expired before
  * either happened).
  */
enum UploadState(val wireName: String) {
  case AwaitingUpload extends UploadState("awaiting_upload")
  case Finalized      extends UploadState("finalized")
  case Abandoned      extends UploadState("abandoned")
}

object UploadState {
  def fromWireName(value: String): Either[String, UploadState] =
    values.find(_.wireName == value).toRight(WireNames.unknown(value, values.map(_.wireName)))
}

/** An `ingest_job` row's lifecycle (spec §4): the table a worker consumes with
  * `SELECT … FOR UPDATE SKIP LOCKED`.
  */
enum JobStatus(val wireName: String) {
  case Queued  extends JobStatus("queued")
  case Running extends JobStatus("running")
  case Ready   extends JobStatus("ready")
  case Failed  extends JobStatus("failed")
}

object JobStatus {
  def fromWireName(value: String): Either[String, JobStatus] =
    values.find(_.wireName == value).toRight(WireNames.unknown(value, values.map(_.wireName)))
}

/** An `artifact_index_job` row's lifecycle (ADR 0037): one version of an approved Maven
  * artifact, from waiting for an indexer to handed over to the ingest queue.
  */
enum ArtifactJobStatus(val wireName: String) {
  case Queued  extends ArtifactJobStatus("queued")
  case Running extends ArtifactJobStatus("running")

  /** The indexer's part is done: its index is an upload in the ingest queue. */
  case Uploaded extends ArtifactJobStatus("uploaded")
  case Failed   extends ArtifactJobStatus("failed")

  /** Nothing to index it from, so trying again would find the same. */
  case Unsupported extends ArtifactJobStatus("unsupported")
}

object ArtifactJobStatus {
  def fromWireName(value: String): Either[String, ArtifactJobStatus] =
    values.find(_.wireName == value).toRight(WireNames.unknown(value, values.map(_.wireName)))
}

/** What an `upload_token` is for (ADR 0037). */
enum TokenScope(val wireName: String) {

  /** Uploads for the repositories it is bound to. */
  case Repositories extends TokenScope("repositories")

  /** An artifact indexer's: claims artifact jobs and uploads what each names. */
  case Artifacts extends TokenScope("artifacts")
}

object TokenScope {
  def fromWireName(value: String): Either[String, TokenScope] =
    values.find(_.wireName == value).toRight(WireNames.unknown(value, values.map(_.wireName)))
}

private object WireNames {

  /** The message a decoder returns for a column value outside its type — which means the
    * row violates the schema's own CHECK, so the error names the value and the alternatives
    * rather than falling back to a default.
    */
  def unknown(value: String, expected: Array[String]): String =
    s"unknown value `$value`, expected one of ${expected.sorted.mkString(", ")}"
}

/** Where a build puts a dependency it resolved (ADR 0036), in Maven's words: the narrowest
  * of the classpaths it is on. `snapshot_dependency.scope`, null where the build tool did
  * not say (scip-java's `*dependencies.txt` carries no scope).
  */
enum DependencyScope(val wireName: String) {

  /** On the compile and the runtime classpath: shipped. */
  case Compile extends DependencyScope("compile")

  /** On the runtime classpath only: shipped, though the code does not compile against it. */
  case Runtime extends DependencyScope("runtime")

  /** On the compile classpath only: the environment the build ships into supplies it. */
  case Provided extends DependencyScope("provided")

  /** On the test classpath only: never shipped. */
  case Test extends DependencyScope("test")
}

object DependencyScope {
  def fromWireName(value: String): Either[String, DependencyScope] =
    values.find(_.wireName == value).toRight(WireNames.unknown(value, values.map(_.wireName)))

  /** Of two scopes one build gives a package, the one closer to shipping it: declaration
    * order, `Compile` first. No scope at all ranks first, since nothing says it is not shipped.
    */
  def widest(a: Option[DependencyScope], b: Option[DependencyScope]): Option[DependencyScope] =
    (a, b) match {
      case (Some(x), Some(y)) => Some(if x.ordinal <= y.ordinal then x else y)
      case _                  => None
    }
}
