package horizon.cli

import scala.jdk.CollectionConverters.*

import cats.effect.IO
import coursierapi.error.CoursierError
import coursierapi.{Complete, Dependency, Fetch, MavenRepository}
import fs2.io.file.Path

/** One version of a library, as a Maven repository names it. */
final case class MavenCoordinates(groupId: String, artifactId: String, version: String) {
  def render: String = s"$groupId:$artifactId:$version"
}

/** A jar and the coordinates it was published under. */
final case class ResolvedJar(coordinates: MavenCoordinates, jar: Path)

/** What a Maven repository published for one version: its binary jar, its sources jar
  * where there is one, and the jars it was compiled against.
  */
final case class FetchedArtifact(
    binary: ResolvedJar,
    sources: Option[Path],
    dependencies: List[ResolvedJar]
)

enum FetchFailure {

  /** The repositories were reached and have no such thing, so asking again will not help. */
  case NotPublished(detail: String)

  /** Something on the way failed; it may not next time. */
  case Unreachable(detail: String)

  def detail: String
}

/** Where an artifact indexer gets what it indexes (ADR 0037). */
trait ArtifactSource[F[_]] {
  def fetch(coordinates: MavenCoordinates): F[Either[FetchFailure, FetchedArtifact]]

  /** The artifact ids of `groupId` that start with `prefix`, as the repositories list
    * them (ADR 0052): how the builds of one library are found, asked by the name they
    * share and without any build's own suffix. Empty for a group nothing publishes, and
    * for a repository that lists nothing.
    */
  def artifactIds(groupId: String, prefix: String): F[List[String]]
}

object ArtifactSource {

  val MavenCentral: String = "https://repo1.maven.org/maven2"

  /** Coursier, over exactly `repositories` and no others.
    *
    * Not Coursier's defaults, which add whatever `COURSIER_REPOSITORIES` and the local Ivy
    * repository hold: the indexer publishes what it fetches to every signed-in person, so
    * a repository that also serves a private library must be named on purpose, not picked
    * up from the environment. The cache is Coursier's usual one. It is keyed by URL, so a
    * file another tool fetched from elsewhere is not found under these repositories.
    */
  def coursier(repositories: List[String]): ArtifactSource[IO] =
    new ArtifactSource[IO] {

      private def fetcher: Fetch =
        Fetch.create().withRepositories(repositories.map(MavenRepository.of)*)

      /** Coursier's completion, which reads the group's directory listing. It answers with
        * what may complete the input, and the artifact ids are the whole names.
        */
      def artifactIds(groupId: String, prefix: String): IO[List[String]] =
        IO.blocking(
          Complete
            .create()
            .withRepositories(repositories.map(MavenRepository.of)*)
            .withInput(s"$groupId:$prefix")
            .complete()
            .getCompletions
            .asScala
            .toList
        ).map(_.filter(_.startsWith(prefix)).distinct.sorted)

      def fetch(coordinates: MavenCoordinates): IO[Either[FetchFailure, FetchedArtifact]] = {
        val dependency =
          Dependency.of(coordinates.groupId, coordinates.artifactId, coordinates.version)
        IO.blocking(fetcher.addDependencies(dependency).fetchResult())
          .flatMap { result =>
            val files = result.getArtifacts.asScala.toList
              .map(entry => entry.getKey.getUrl -> Path.fromNioPath(entry.getValue.toPath))
            val jars = result.getDependencies.asScala.toList.flatMap { resolved =>
              val of = MavenCoordinates(
                resolved.getModule.getOrganization,
                resolved.getModule.getName,
                resolved.getVersion
              )
              jarOf(of, files).map(ResolvedJar(of, _))
            }
            jars.find(_.coordinates == coordinates) match {
              case None =>
                IO.pure(
                  Left(
                    FetchFailure.NotPublished(
                      s"${coordinates.render} publishes no jar (a BOM or a parent POM, perhaps)"
                    )
                  )
                )
              case Some(binary) =>
                sourcesOf(dependency, coordinates).map(
                  _.map(sources => FetchedArtifact(binary, sources, jars.filterNot(_ == binary)))
                )
            }
          }
          .recover { case error: CoursierError => Left(classify(coordinates, error)) }
      }

      /** `Right(None)` when the artifact publishes no sources jar: Coursier reports a missing
        * classifier as a "not found" error, and that is the one failure here that is an
        * answer rather than an accident. Any other `CoursierError` (network outage, 5xx,
        * timeout) stays `Left(FetchFailure.Unreachable)` so the job is retried rather than
        * permanently marked unsupported.
        */
      private def sourcesOf(
          dependency: Dependency,
          coordinates: MavenCoordinates
      ): IO[Either[FetchFailure, Option[Path]]] =
        IO.blocking(
          fetcher
            .addDependencies(dependency.withTransitive(false))
            .withMainArtifacts(false)
            .withClassifiers(Set("sources").asJava)
            .fetch()
            .asScala
            .toList
        ).map(files =>
          Right(
            files
              .map(file => Path.fromNioPath(file.toPath))
              .find(_.fileName.toString == sourcesName(coordinates))
          )
        ).recover { case error: CoursierError =>
          classify(coordinates, error) match {
            case _: FetchFailure.NotPublished => Right(None)
            case unreachable                  => Left(unreachable)
          }
        }
    }

  private[cli] def sourcesName(coordinates: MavenCoordinates): String =
    s"${coordinates.artifactId}-${coordinates.version}-sources.jar"

  /** The file fetched for `coordinates`' own jar, found by where a Maven repository keeps
    * it: `<group as a path>/<artifact>/<version>/<artifact>-<version>.jar`. Coursier
    * returns files and resolved coordinates as two lists, and the layout is what ties them.
    */
  private[cli] def jarOf(
      coordinates: MavenCoordinates,
      files: List[(String, Path)]
  ): Option[Path] = {
    val group  = coordinates.groupId.replace('.', '/')
    val suffix =
      s"/$group/${coordinates.artifactId}/${coordinates.version}/" +
        s"${coordinates.artifactId}-${coordinates.version}.jar"
    files.collectFirst { case (url, file) if url.endsWith(suffix) => file }
  }

  /** Coursier says "not found" for a module no repository has, and something else for a
    * repository it could not reach. Keep a trimmed excerpt of Coursier's own message so a
    * missing transitive dependency is not obscured behind the target artifact's coordinates.
    */
  private[cli] def classify(coordinates: MavenCoordinates, error: CoursierError): FetchFailure = {
    val message = Option(error.getMessage).getOrElse(error.toString)
    if message.toLowerCase.contains("not found") then
      FetchFailure.NotPublished(
        s"${coordinates.render} (or one of its dependencies) is not in the Maven repositories " +
          "this indexer reads. If it is one of your own libraries, index its repository " +
          s"instead.\n${message.take(1000)}"
      )
    else FetchFailure.Unreachable(message.take(1000))
  }
}
