package horizon.auth

import scala.concurrent.duration.*

import cats.effect.{Clock, Deferred, IO, Ref}
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{Decoder, Json}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.headers.{Accept, Authorization}
import org.http4s.{AuthScheme, Credentials, Headers, MediaType, Method, Request, Status, Uri}

import horizon.db.GheRepoId

/** A repository GHE says is a sync repository (ADR 0029): Horizon's App is installed on it,
  * for selected repositories only. `id` is GHE's id for it, which an Actions token's
  * `repository_id` must name; `ownerId` is its organization's, which the repository an
  * upload is for must share; `defaultBranch` is the one branch whose jobs may upload.
  */
final case class SyncRepository(
    id: GheRepoId,
    fullName: String,
    ownerId: GheAccountId,
    defaultBranch: String
) {

  /** Whether GHE's `target` belongs to this sync repository's organization, by GHE's id for
    * it, so that no name that changed hands decides it.
    */
  def covers(target: GheRepository): Either[DelegationError, Unit] =
    Either.cond(
      target.ownerId == ownerId,
      (),
      DelegationError.OtherOrganization(token = fullName, upload = target.fullName)
    )
}

/** What GHE says of one repository as a sync repository. Every answer but `Designated`
  * refuses an upload for another repository.
  */
enum SyncDesignation {
  case Designated(repository: SyncRepository)

  /** Horizon's App is not installed on it, or the installation does not include it. */
  case NotInstalled

  /** The App is installed on every repository of the organization. Each would be a sync
    * repository, so none is.
    */
  case AllRepositories

  /** This Horizon has no App, so has no sync repositories. */
  case NoApp
}

/** Why a valid Actions token for one repository does not cover an upload for another
  * ([[OidcClaims.mayDelegate]], [[OidcClaims.delegatedBy]], [[SyncRepository.covers]]).
  */
enum DelegationError {
  case OtherOrganization(token: String, upload: String)
  case PullRequest(event: String)
  case NoApp
  case NotInstalled(repository: String)
  case AllRepositories(repository: String)

  /** GHE's sync repository under the token's name is not the token's repository. */
  case OtherRepository(repository: String)
  case NotDefaultBranch(ref: String, defaultBranch: String)
}

/** Horizon's two GHE Apps (ADR 0029). They have to be two because an App has one
  * installation per organization, and the two installations answer different questions:
  *
  *   - `sync` is installed on the organization's sync repository only ("Only select
  *     repositories"); where it is installed is the designation, so it needs no permission
  *     but the `Metadata: read` every App has;
  *   - `reader` is installed on all of the organization's repositories with `Metadata:
  *     read`, so that Horizon can describe the repository a sync job uploads for itself,
  *     without the job sending a GHE token along.
  */
final case class SyncApps(sync: GheAppConfig, reader: GheAppConfig)

/** Which repositories are sync repositories, and what the repositories they upload for are,
  * by GHE's answers to Horizon's Apps.
  */
trait SyncRepositories[F[_]] {

  /** `owner/name`'s designation, asked as the sync App. Fails when GHE cannot be asked;
    * nothing is assumed then.
    */
  def designation(owner: String, name: String): F[SyncDesignation]

  /** `owner/name` as GHE describes it to the reader App: which repository it is, how
    * visible, its default branch and organization. `None` when the reader App is not
    * installed on it, or it does not exist. Fails when GHE cannot be asked.
    */
  def describe(owner: String, name: String): F[Option[GheRepository]]
}

object SyncRepositories {

  /** How long one answer is kept: an uninstalled App stops a sync repository's uploads
    * within it, and a batch of uploads asks GHE once.
    */
  val DefaultTtl: FiniteDuration = 5.minutes

  val DefaultTimeout: FiniteDuration = 10.seconds

  /** A Horizon without its Apps: no repository is a sync repository. */
  val disabled: SyncRepositories[IO] =
    new SyncRepositories[IO] {
      def designation(owner: String, name: String): IO[SyncDesignation] =
        IO.pure(SyncDesignation.NoApp)
      def describe(owner: String, name: String): IO[Option[GheRepository]] =
        IO.pure(None)
    }

  /** GHE's answers, through [[cached]]. */
  def instance(
      client: Client[IO],
      apiBase: Uri,
      apps: SyncApps,
      ttl: FiniteDuration = DefaultTtl
  ): IO[SyncRepositories[IO]] =
    cached(fromGhe(client, apiBase, apps), ttl)

  /** `source`'s designations behind a cache of `ttl` per repository, its name compared
    * without case, as GHE compares it. Concurrent questions about one repository share one
    * answer. A failure is not kept: the next question asks again. Descriptions are not kept:
    * each upload asks once.
    */
  def cached(
      source: SyncRepositories[IO],
      ttl: FiniteDuration,
      timeout: FiniteDuration = DefaultTimeout
  ): IO[SyncRepositories[IO]] =
    Ref.of[IO, Map[String, Entry]](Map.empty).map { cache =>
      new SyncRepositories[IO] {

        def describe(owner: String, name: String): IO[Option[GheRepository]] =
          source.describe(owner, name).timeout(timeout)

        def designation(owner: String, name: String): IO[SyncDesignation] = {
          val key = s"$owner/$name".toLowerCase
          (IO.monotonic, Deferred[IO, Either[Throwable, SyncDesignation]]).flatMapN { (now, fresh) =>
            cache.modify { entries =>
              entries.get(key) match {
                case Some(entry) if entry.expiresAt > now => (entries, entry.result.get.rethrow)
                case _                                    =>
                  val live = entries.filter((_, entry) => entry.expiresAt > now)
                  (live.updated(key, Entry(now + ttl, fresh)), load(key, owner, name, fresh))
              }
            }.flatten
          }
        }

        /** Uncancelable so the [[Deferred]] every waiter shares is always completed. */
        private def load(
            key: String,
            owner: String,
            name: String,
            fresh: Deferred[IO, Either[Throwable, SyncDesignation]]
        ): IO[SyncDesignation] =
          source
            .designation(owner, name)
            .timeout(timeout)
            .attempt
            .flatTap {
              case Left(_) =>
                cache.update(entries =>
                  if entries.get(key).exists(_.result eq fresh) then entries - key else entries
                )
              case Right(_) => IO.unit
            }
            .flatTap(fresh.complete)
            .uncancelable
            .rethrow
      }
    }

  private final case class Entry(
      expiresAt: FiniteDuration,
      result: Deferred[IO, Either[Throwable, SyncDesignation]]
  )

  /** GHE asked as Horizon's Apps, none of it cached here.
    *
    * A designation asks as the sync App whether it is installed on the repository, for
    * selected repositories only, and then reads the repository through that installation
    * ([[AsApp.installationOf]], [[AsApp.describe]]). A description reads the repository
    * through the reader App's installation the same way.
    */
  def fromGhe(client: Client[IO], apiBase: Uri, apps: SyncApps): SyncRepositories[IO] =
    new SyncRepositories[IO] {

      private val sync   = new AsApp(client, apiBase, apps.sync)
      private val reader = new AsApp(client, apiBase, apps.reader)

      def designation(owner: String, name: String): IO[SyncDesignation] =
        sync.installationOf(owner, name).flatMap {
          case None                                         => IO.pure(SyncDesignation.NotInstalled)
          case Some(found) if found.selection != "selected" =>
            IO.pure(SyncDesignation.AllRepositories)
          case Some(found) =>
            sync.describe(found, owner, name).map {
              case Some(repository) =>
                SyncDesignation.Designated(
                  SyncRepository(
                    repository.id,
                    repository.fullName,
                    repository.ownerId,
                    repository.defaultBranch
                  )
                )
              case None => SyncDesignation.NotInstalled
            }
        }

      def describe(owner: String, name: String): IO[Option[GheRepository]] =
        reader.installationOf(owner, name).flatMap {
          case None        => IO.pure(None)
          case Some(found) => reader.describe(found, owner, name)
        }
    }

  /** One App's installation on a repository's account. */
  private final case class Installation(id: Long, selection: String)

  /** GHE asked as one App, about one repository at a time:
    *
    *   1. `GET /repos/{owner}/{name}/installation`, as the App: whether the App is installed
    *      on the repository's account, and for which repositories;
    *   2. `POST /app/installations/{id}/access_tokens`, as the App: a token for that
    *      installation, limited to this one repository and to reading its metadata, which
    *      GHE refuses unless the installation includes it;
    *   3. `GET /repos/{owner}/{name}`, with that token: the repository's id, visibility,
    *      organization and default branch.
    *
    * The installation token is used for the third call and dropped.
    */
  private final class AsApp(client: Client[IO], apiBase: Uri, app: GheAppConfig) {

    private val repositories = GheRepositoryLookup.instance(client, apiBase)

    def installationOf(owner: String, name: String): IO[Option[Installation]] =
      valid(owner, name) *> jwt.flatMap { token =>
        val path = s"/repos/$owner/$name/installation"
        client
          .run(asApp(token, Method.GET, apiBase / "repos" / owner / name / "installation"))
          .use { response =>
            response.status match {
              case Status.NotFound            => IO.pure(None)
              case status if status.isSuccess =>
                decoded(response.as[Json], path)(using installation).map(Some(_))
              case status => IO.raiseError(IllegalStateException(s"GHE $path answered $status"))
            }
          }
      }

    /** `owner/name` through `found`, `None` if the installation does not include it. */
    def describe(found: Installation, owner: String, name: String): IO[Option[GheRepository]] =
      valid(owner, name) *> tokenFor(found.id, name).flatMap {
        case None        => IO.pure(None)
        case Some(token) =>
          repositories
            .describe(token, owner, name)
            .map(_.filter(_.fullName.equalsIgnoreCase(s"$owner/$name")))
      }

    private def jwt: IO[String] =
      Clock[IO].realTimeInstant.flatMap(now => IO(GheAppJwt.sign(app, now)))

    private def tokenFor(installationId: Long, name: String): IO[Option[String]] =
      jwt.flatMap { token =>
        val path    = s"/app/installations/$installationId/access_tokens"
        val request = asApp(
          token,
          Method.POST,
          apiBase / "app" / "installations" / installationId.toString / "access_tokens"
        ).withEntity(
          Json.obj(
            "repositories" -> Json.arr(name.asJson),
            "permissions"  -> Json.obj("metadata" -> "read".asJson)
          )
        )
        client.run(request).use { response =>
          response.status match {
            // The installation is gone, or does not include this repository.
            case Status.NotFound | Status.UnprocessableEntity => IO.pure(None)
            case status if status.isSuccess                   =>
              decoded(response.as[Json], path)(using Decoder.instance(_.get[String]("token")))
                .map(Some(_))
            case status => IO.raiseError(IllegalStateException(s"GHE $path answered $status"))
          }
        }
      }

    private def valid(owner: String, name: String): IO[Unit] =
      IO.raiseUnless(
        GheRepositoryLookup.isValidSegment(owner) && GheRepositoryLookup.isValidSegment(name)
      )(IllegalArgumentException(s"invalid repository name: $owner/$name"))

    private def decoded[A](body: IO[Json], path: String)(using Decoder[A]): IO[A] =
      body.flatMap(json =>
        IO.fromEither(
          json.as[A].left.map(failure => IllegalStateException(s"GHE $path: ${failure.message}"))
        )
      )
  }

  private val installation: Decoder[Installation] =
    Decoder.instance(cursor =>
      (cursor.get[Long]("id"), cursor.get[String]("repository_selection")).mapN(Installation.apply)
    )

  private def asApp(jwt: String, method: Method, uri: Uri): Request[IO] =
    Request[IO](method, uri).withHeaders(
      Headers(
        Authorization(Credentials.Token(AuthScheme.Bearer, jwt)),
        Accept(MediaType.application.json)
      )
    )
}
