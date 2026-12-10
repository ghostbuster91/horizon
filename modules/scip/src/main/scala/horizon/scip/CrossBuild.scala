package horizon.scip

/** How a library built for several Scala versions and platforms names its artifacts
  * (ADR 0052): the name they share, then the platform's suffix if it is not the JVM, then
  * the Scala version's.
  *
  * {{{
  * cats-core_3            cats-core, JVM, Scala 3
  * cats-core_2.13         cats-core, JVM, Scala 2.13
  * cats-core_sjs1_3       cats-core, Scala.js 1, Scala 3
  * cats-core_native0.5_3  cats-core, Scala Native 0.5, Scala 3
  * kind-projector_2.13.12 kind-projector, for one full compiler version
  * }}}
  *
  * A library that is not built for a Scala version has no such suffix and no other build:
  * `guava` is `guava`. The reading is a convention, sbt's and Mill's, and nothing in a
  * Maven repository says an artifact follows it; an indexer asks the repository which
  * artifacts there are, and this says which of them are builds of one. The api reads it
  * too, to show an admin the builds of a library as one line, and for nothing else: an
  * approval is expanded by what the repositories have, not by what a name looks like.
  * `PackageCoordinates.localName` reads it for a repository's own modules (ADR 0053),
  * where the convention is the build's own: the builds of one module are one local package.
  */
object CrossBuild {

  private val Suffixed =
    """^(.+?)(?:_(?:sjs|native)[0-9]+(?:\.[0-9]+)*)?_(?:2\.[0-9]+(?:\.[0-9]+)*|3(?:\.[0-9]+)*)$""".r

  /** The name an artifact's builds share, or `None` for an artifact that is nobody's build. */
  def baseOf(artifactId: String): Option[String] =
    artifactId match {
      case Suffixed(base) => Some(base)
      case _              => None
    }

  /** The artifacts among `artifactIds` that are builds of the library called `base`. */
  def buildsOf(base: String, artifactIds: List[String]): List[String] =
    artifactIds.filter(id => baseOf(id).contains(base)).distinct.sorted
}
