package horizon.auth

import cats.effect.IO
import io.circe.{Decoder, Json}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.headers.{Accept, Authorization}
import org.http4s.{AuthScheme, Credentials, Headers, MediaType, Method, Request, Uri}

import horizon.db.GheRepoId

/** The private repositories GHE lets one user read, each by GHE's own id and by its
  * lowercase `owner/name` (GHE names are case-insensitive, and Horizon's `repo` rows keep
  * whatever case the upload spelled them in).
  *
  * A `repo` row that knows its GHE id is granted by id and by nothing else (ADR 0023): the
  * name it is filed under does not decide who reads it, so nothing that can change a name
  * can change that. A row no upload has given an id yet is granted by name, as before.
  */
final case class GheGrants(ids: Set[GheRepoId], names: Set[String]) {

  /** Whether these grants cover the `repo` row with this GHE id, or else this name. */
  def covers(gheId: Option[GheRepoId], fullName: String): Boolean =
    gheId.fold(names(fullName.toLowerCase))(ids)

  def ++(other: GheGrants): GheGrants = GheGrants(ids ++ other.ids, names ++ other.names)
}

object GheGrants {
  val none: GheGrants = GheGrants(Set.empty, Set.empty)

  def of(repositories: Iterable[(GheRepoId, String)]): GheGrants =
    GheGrants(repositories.map(_._1).toSet, repositories.map(_._2.toLowerCase).toSet)
}

/** Spec §5's per-user half of authorization: which private repositories GHE lets the
  * owner of an access token read.
  */
trait GheRepositories[F[_]] {
  def readablePrivate(accessToken: String): F[GheGrants]
}

object GheRepositories {

  /** GHE's maximum `per_page`. */
  val PageSize: Int = 100

  /** 10 000 private repositories. Past it the result is the repositories read so far: a
    * subset, so a viewer with more sees less, never more.
    */
  val MaxPages: Int = 100

  /** `GET /user/repos?visibility=private`: every private repository the token's owner can
    * read, whether they own it, collaborate on it, or reach it through an organization or a
    * team (the endpoint's default `affiliation` is all three). An organization enforcing
    * SAML SSO the token was not authorized for is left out by GHE itself, which is the
    * right failure: it denies.
    */
  def instance(client: Client[IO], apiBase: Uri): GheRepositories[IO] =
    new GheRepositories[IO] {

      def readablePrivate(accessToken: String): IO[GheGrants] =
        from(accessToken, 1, GheGrants.none)

      private def from(accessToken: String, page: Int, read: GheGrants): IO[GheGrants] =
        fetchPage(accessToken, page).flatMap { repositories =>
          val all = read ++ GheGrants.of(repositories)
          if repositories.size < PageSize || page >= MaxPages then IO.pure(all)
          else from(accessToken, page + 1, all)
        }

      private def fetchPage(accessToken: String, page: Int): IO[List[(GheRepoId, String)]] = {
        val uri = (apiBase / "user" / "repos")
          .withQueryParam("visibility", "private")
          .withQueryParam("per_page", PageSize)
          .withQueryParam("page", page)
        client
          .expect[Json](authorized(accessToken, uri))
          .flatMap(json =>
            IO.fromEither(
              json
                .as(using repositories)
                .left
                .map(failure => IllegalStateException(s"GHE /user/repos: ${failure.message}"))
            )
          )
      }
    }

  /** A `GET` to GHE's REST API as the owner of `accessToken`. */
  private[auth] def authorized(accessToken: String, uri: Uri): Request[IO] =
    Request[IO](Method.GET, uri).withHeaders(
      Headers(
        Authorization(Credentials.Token(AuthScheme.Bearer, accessToken)),
        Accept(MediaType.application.json)
      )
    )

  private val repositories: Decoder[List[(GheRepoId, String)]] =
    Decoder.decodeList(using
      Decoder.instance(cursor =>
        for {
          id       <- cursor.get[Long]("id")
          fullName <- cursor.get[String]("full_name")
        } yield (GheRepoId(id), fullName)
      )
    )
}
