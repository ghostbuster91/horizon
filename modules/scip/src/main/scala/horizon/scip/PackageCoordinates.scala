package horizon.scip

/** The package a global symbol belongs to, classified by *name* (notes §9).
  *
  * The manager field in the symbol string is always literally `maven`, including for
  * JDK symbols (`scip-java maven jdk 17 java/lang/String#`), so it carries no
  * information and must not be used as a discriminator. The name does:
  *
  *   - `.`                    → [[Unknown]], the unknown-package sentinel (notes §8)
  *   - `./<name>`             → [[Unknown]] too: a package its repository's upload made
  *                              local (ADR 0053), which no other repository can name
  *   - `jdk`                  → [[Jdk]]
  *   - `maven/<group>/<art>`  → [[Maven]], slash-separated — never `group:artifact`
  *   - anything else          → [[Other]], preserved verbatim rather than guessed at
  */
enum PackageCoordinates {

  /** `. .` — scip-java could not attribute the symbol to any package.
    *
    * These symbols are repo-local and **collide across repositories**: two unrelated
    * services that each contain a `minimized/Methods#` emit byte-identical strings. For
    * a leaf repository this is the normal, expected state rather than a misconfiguration
    * (spec §7), which is exactly why it is dangerous — the common path, not an edge case.
    *
    * Also a local package (`./<name>`, [[PackageCoordinates.isLocal]]): a package a build
    * gave coordinates and its repository says it does not publish. It is no package to
    * anything that asks for one, and keeps its name only to tell a repository's own
    * modules apart.
    */
  case Unknown

  case Jdk(version: String)
  case Maven(groupId: String, artifactId: String, version: String)
  case Other(name: String, version: String)

  /** The package-name field as it appears in the symbol string. */
  def packageName: String = this match {
    case Unknown              => PackageCoordinates.SentinelName
    case Jdk(_)               => "jdk"
    case Maven(group, art, _) => s"maven/$group/$art"
    case Other(name, _)       => name
  }

  /** The package-version field as it appears in the symbol string. */
  def packageVersion: String = this match {
    case Unknown              => PackageCoordinates.SentinelName
    case Jdk(version)         => version
    case Maven(_, _, version) => version
    case Other(_, version)    => version
  }
}

object PackageCoordinates {

  /** Classifies the raw `(name, version)` pair lifted out of a symbol string.
    *
    * Total by construction: an unrecognised name becomes [[Other]] rather than an error.
    * Horizon is not the authority on what package managers exist, and refusing to ingest
    * a symbol because its coordinates came from an indexer we have not seen before would
    * trade a working link for nothing.
    */
  def classify(name: String, version: String): PackageCoordinates =
    if isLocal(name) then Unknown
    else if name == "jdk" then Jdk(version)
    else
      // -1: a negative limit keeps trailing empty strings. `"maven/g/a/".split("/")` with
      // the default limit drops the trailing empty and returns exactly `["maven","g","a"]`
      // — the same three elements as a well-formed coordinate — so a name with a stray
      // trailing slash would silently pass as Maven instead of falling through to Other.
      name.split("/", -1) match {
        // groupId and artifactId are themselves slash-free by Maven's own rules, so an
        // exact three-way split is the whole check — no escaping to undo.
        case Array("maven", group, artifact) if group.nonEmpty && artifact.nonEmpty =>
          Maven(group, artifact, version)
        case _ => Other(name, version)
      }

  /** `Package.EMPTY.repoName` in scip-java: the unknown-package marker, for both the
    * name and the version field.
    */
  val SentinelName: String = "."

  /** What the name of a local package starts with (ADR 0053): `./maven/com.acme/app`.
    *
    * No indexer writes it. `horizon upload --all-packages-local` does, for every package
    * the upload's indexes define. No package manager's names begin with `./`, so a name
    * that does is never one a build resolved.
    */
  val LocalPrefix: String = "./"

  /** Whether `name` is no package another repository can name: the sentinel, or a local
    * package. Every rule made for the sentinel (the repository in its hash and its key,
    * the stop in resolution, no `package` row) is a rule for both.
    */
  def isLocal(name: String): Boolean = name == SentinelName || name.startsWith(LocalPrefix)

  /** The name `name` goes by once it is local: [[LocalPrefix]] and the name, which for a
    * Maven artifact is the one its builds share ([[CrossBuild]]).
    *
    * So two modules of one repository stay two packages, where the sentinel would make
    * them one, and the builds of one module (`app_3`, `app_2.13`, `app_sjs1_3`) are one:
    * the sources they share define each class once, not once for each build. A name that
    * is local already is left as it is.
    */
  def localName(name: String): String =
    if isLocal(name) then name
    else
      LocalPrefix + (classify(name, SentinelName) match {
        case Maven(group, artifact, _) =>
          s"maven/$group/${CrossBuild.baseOf(artifact).getOrElse(artifact)}"
        case _ => name
      })
}
