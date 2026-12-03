package horizon.auth

import cats.effect.IO
import io.circe.{Decoder, DecodingFailure, Json}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.{Status, Uri}

import horizon.db.{GheRepoId, Visibility}

/** One repository as GHE describes it to the owner of an access token.
  *
  * `id` is GHE's own, which a rename does not change and a new repository under the same
  * name does not share (ADR 0023). `canPush` is false when GHE does not say: it reports
  * `permissions` for a user's token, but not for a GitHub App installation token, which is
  * what a Jenkins-style CI usually holds. Only a human upload's authorization reads it
  * (ADR 0018). `defaultBranch` is the branch that stands for the repository across
  * repositories (ADR 0027), as a bare name, `main` and not `refs/heads/main`. `ownerId` is
  * GHE's id for the organization or user that owns it, which says whether a sync
  * repository's organization is this repository's (ADR 0029).
  */
final case class GheRepository(
    id: GheRepoId,
    fullName: String,
    visibility: Visibility,
    canPush: Boolean,
    defaultBranch: String,
    ownerId: GheAccountId
)

/** GHE's answer, for one repository, to "how visible is it, and may this token's owner push
  * to it" — asked with the uploader's own token (ADR 0018), or with an installation token
  * of one of Horizon's own Apps (`SyncRepositories`, ADR 0029).
  */
trait GheRepositoryLookup[F[_]] {

  /** `GET /repos/{owner}/{name}`. `None` when the token cannot see it: GHE answers 404 for
    * a repository that exists but is hidden from the token, as for one that does not exist.
    * A renamed repository is an error, since GHE answers its old name with a redirect this
    * does not follow.
    */
  def describe(accessToken: String, owner: String, name: String): F[Option[GheRepository]]
}

object GheRepositoryLookup {

  private val ValidSegment = "^[A-Za-z0-9._-]+$".r

  /** Rejects path-traversal segments (`.`, `..`), slashes, whitespace, and control
    * characters before they can be interpolated into a GHE REST path.
    */
  def isValidSegment(segment: String): Boolean =
    segment.nonEmpty && segment != "." && segment != ".." && ValidSegment.matches(segment)

  def instance(client: Client[IO], apiBase: Uri): GheRepositoryLookup[IO] =
    new GheRepositoryLookup[IO] {

      def describe(accessToken: String, owner: String, name: String): IO[Option[GheRepository]] =
        if !isValidSegment(owner) || !isValidSegment(name) then
          IO.raiseError(IllegalArgumentException(s"invalid repository name: $owner/$name"))
        else {
          val path = s"/repos/$owner/$name"
          client.run(GheRepositories.authorized(accessToken, apiBase / "repos" / owner / name)).use {
            response =>
              response.status match {
                case Status.NotFound            => IO.pure(None)
                case status if status.isSuccess =>
                  response
                    .as[Json]
                    .flatMap(json =>
                      IO.fromEither(
                        json
                          .as(using repository)
                          .left
                          .map(failure => IllegalStateException(s"GHE $path: ${failure.message}"))
                      )
                    )
                    .map(Some(_))
                case status => IO.raiseError(IllegalStateException(s"GHE $path answered $status"))
              }
          }
        }
    }

  /** How visible a repository object from GHE says it is, in a REST answer and in a webhook
    * delivery alike: `visibility` where GHE reports it; otherwise only `private`, which an
    * older GHE also sets on an `internal` repository, so its absence reads as the more
    * hidden answer.
    */
  private[auth] val visibility: Decoder[Visibility] =
    Decoder.instance { cursor =>
      for {
        reported   <- cursor.get[Option[String]]("visibility")
        isPrivate  <- cursor.get[Option[Boolean]]("private")
        visibility <- reported match {
                        case Some(wire) =>
                          Visibility
                            .fromWireName(wire)
                            .left
                            .map(DecodingFailure(_, cursor.downField("visibility").history))
                        case None =>
                          Right(
                            if isPrivate.contains(false) then Visibility.Public
                            else Visibility.Private
                          )
                      }
      } yield visibility
    }

  private val repository: Decoder[GheRepository] =
    Decoder.instance { cursor =>
      for {
        id       <- cursor.get[Long]("id")
        fullName <- cursor.get[String]("full_name")
        visible  <- cursor.as(using visibility)
        canPush  <- cursor.downField("permissions").get[Option[Boolean]]("push").orElse(Right(None))
        branch   <- cursor.get[String]("default_branch")
        owner    <- cursor.downField("owner").get[Long]("id")
      } yield GheRepository(
        GheRepoId(id),
        fullName,
        visible,
        canPush.contains(true),
        branch,
        GheAccountId(owner)
      )
    }
}
