package horizon.auth

import cats.effect.IO
import io.circe.{Decoder, Json}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.headers.{Accept, Authorization}
import org.http4s.{AuthScheme, Credentials, Headers, MediaType, Method, Request, Uri}

/** Spec §5's per-user half of authorization: which private repositories GHE lets the
  * owner of an access token read.
  *
  * Repositories are named as lowercase `owner/name`, since GHE names are case-insensitive
  * and Horizon's `repo` rows keep whatever case the upload spelled them in.
  */
trait GheRepositories[F[_]] {
  def readablePrivate(accessToken: String): F[Set[String]]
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

      def readablePrivate(accessToken: String): IO[Set[String]] = from(accessToken, 1, Set.empty)

      private def from(accessToken: String, page: Int, read: Set[String]): IO[Set[String]] =
        fetchPage(accessToken, page).flatMap { names =>
          val all = read ++ names
          if names.size < PageSize || page >= MaxPages then IO.pure(all)
          else from(accessToken, page + 1, all)
        }

      private def fetchPage(accessToken: String, page: Int): IO[List[String]] = {
        val uri = (apiBase / "user" / "repos")
          .withQueryParam("visibility", "private")
          .withQueryParam("per_page", PageSize)
          .withQueryParam("page", page)
        client
          .expect[Json](authorized(accessToken, uri))
          .flatMap(json =>
            IO.fromEither(
              json
                .as(using fullNames)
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

  private val fullNames: Decoder[List[String]] =
    Decoder.decodeList(using Decoder.decodeString.at("full_name").map(_.toLowerCase))
}
