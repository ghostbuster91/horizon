package horizon.scip

/** The package a global symbol belongs to, classified by *name* (notes §9).
  *
  * The manager field in the symbol string is always literally `maven`, including for
  * JDK symbols (`scip-java maven jdk 17 java/lang/String#`), so it carries no
  * information and must not be used as a discriminator. The name does:
  *
  *   - `.`                    → [[Unknown]], the unknown-package sentinel (notes §8)
  *   - `jdk`                  → [[Jdk]]
  *   - `maven/<group>/<art>`  → [[Maven]], slash-separated — never `group:artifact`
  *   - anything else          → [[Other]], preserved verbatim rather than guessed at
  */
enum ResolvedDependencys {

  /** `. .` — scip-java could not attribute the symbol to any package.
    *
    * These symbols are repo-local and **collide across repositories**: two unrelated
    * services that each contain a `minimized/Methods#` emit byte-identical strings. For
    * a leaf repository this is the normal, expected state rather than a misconfiguration
    * (spec §7), which is exactly why it is dangerous — the common path, not an edge case.
    */
  case Unknown

  case Jdk(version: String)
  case Maven(groupId: String, artifactId: String, version: String)
  case Other(name: String, version: String)

  /** The package-name field as it appears in the symbol string. */
  def packageName: String = this match {
    case Unknown              => ResolvedDependencys.SentinelName
    case Jdk(_)               => "jdk"
    case Maven(group, art, _) => s"maven/$group/$art"
    case Other(name, _)       => name
  }

  /** The package-version field as it appears in the symbol string. */
  def packageVersion: String = this match {
    case Unknown              => ResolvedDependencys.SentinelName
    case Jdk(version)         => version
    case Maven(_, _, version) => version
    case Other(_, version)    => version
  }
}

object ResolvedDependencys {

  /** Classifies the raw `(name, version)` pair lifted out of a symbol string.
    *
    * Total by construction: an unrecognised name becomes [[Other]] rather than an error.
    * Horizon is not the authority on what package managers exist, and refusing to ingest
    * a symbol because its coordinates came from an indexer we have not seen before would
    * trade a working link for nothing.
    */
  def classify(name: String, version: String): ResolvedDependencys =
    if name == SentinelName then Unknown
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
}
