package horizon.ingest

import cats.effect.IO
import cats.syntax.all.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.db.{Codecs, GheRepoId, Visibility}
import horizon.scip.RepoId

/** The `repo` row Horizon holds for one GHE repository id, under the name it has there. */
final case class KnownRepo(id: RepoId, org: String, name: String) {
  def fullName: String = s"$org/$name"
}

/** What GHE's current name for a repository did to its row ([[RepoIdentity.follow]]). */
enum Followed {

  /** The row already has that name. */
  case Unchanged(repo: KnownRepo)

  /** The row was renamed. `from` and `to` are `owner/name`. */
  case Renamed(repo: RepoId, from: String, to: String)

  /** Another row holds that name, so this one keeps its own. */
  case NameTaken(repo: KnownRepo)
}

/** Which `repo` row is which GHE repository (ADR 0023).
  *
  * A row used to be whatever GHE served under its `org/name`. A name is not an identity:
  * a repository can be renamed or moved to another owner, and a new repository can take a
  * name an old one gave up. So a row that has been uploaded to also carries GHE's own id
  * for its repository, and that decides which row an upload lands on, who is granted a
  * private one, and which row a webhook delivery is about. The name is then just what GHE
  * calls the repository now.
  *
  * A row without an id (`horizon repo register` made it, or no upload has touched it since
  * the column appeared) is still known by name alone, until the first upload under that
  * name gives it one.
  */
final class RepoIdentity private (session: Session[IO]) {

  def find(gheId: GheRepoId): IO[Option[KnownRepo]] =
    session.option(RepoIdentityStatements.byGheId)(gheId)

  /** An upload's handshake: the row for the repository GHE just described, under the name
    * and with the visibility and default branch GHE gave for it (ADR 0018).
    *
    * GHE's answer says two things, that this id is the repository and that this name is
    * its name, and the rows are made to agree with both:
    *
    *   - the row with this id is the repository, whatever name it had: a rename the
    *     webhook never delivered is caught up here;
    *   - failing that, a row of this name with no id yet becomes it;
    *   - failing that, it is a repository Horizon has not seen, and gets a new row.
    *
    * A different row holding the name is [[retire retired]] first: GHE says the name is
    * no longer its repository's. That is what keeps a new repository under an old name
    * from inheriting the old one's snapshots.
    *
    * Without an id (a caller that is not an upload), the row is found by name, as before.
    */
  def record(repo: RepoCoordinates): IO[RepoId] =
    repo.gheId match {
      case None        => session.unique(RepoIdentityStatements.upsertByName)(repo)
      case Some(gheId) =>
        session.transaction.use { _ =>
          for {
            _      <- session.unique(RepoIdentityStatements.lock)
            byId   <- session.option(RepoIdentityStatements.byGheId)(gheId)
            byName <- session.option(RepoIdentityStatements.byName)((repo.org, repo.name))
            id     <- (byId, byName) match {
                    case (Some(known), Some((named, _))) if known.id == named =>
                      refresh(known.id, repo, gheId)
                    case (Some(known), None) =>
                      rename(known.id, repo) *> refresh(known.id, repo, gheId)
                    case (Some(known), Some((other, otherGheId))) =>
                      // A row that has no identity of its own was bound to the name, so
                      // what was bound to it goes with the name.
                      handOverTokens(other, known.id).whenA(otherGheId.isEmpty) *>
                        retire(other) *> rename(known.id, repo) *> refresh(known.id, repo, gheId)
                    case (None, Some((named, None))) =>
                      refresh(named, repo, gheId)
                    case (None, Some((other, Some(_)))) =>
                      retire(other) *> session.unique(RepoIdentityStatements.insert)(repo)
                    case (None, None) =>
                      session.unique(RepoIdentityStatements.insert)(repo)
                  }
          } yield id
        }
    }

  /** Ingest's own lookup: the repository's row, by GHE's id when the caller has it, so a
    * rename that lands while a job waits does not send its snapshot to another row.
    * Otherwise by name, creating the row if a caller got here without an upload. An
    * existing row keeps its visibility (ADR 0021).
    */
  def resolve(repo: RepoCoordinates): IO[RepoId] =
    repo.gheId.flatTraverse(find).flatMap {
      case Some(known) => IO.pure(known.id)
      case None        => session.unique(RepoIdentityStatements.resolveByName)(repo)
    }

  /** GHE's webhook says the repository with this id is called `org/name` now. Its row
    * takes that name if no other row has it; `None` if Horizon has no row with this id.
    *
    * It never touches another row. If the name is taken, sorting that out is left to the
    * next upload, which brings GHE's answer from a source that cannot be replayed.
    */
  def follow(gheId: GheRepoId, org: String, name: String): IO[Option[Followed]] =
    session.transaction.use { _ =>
      session.unique(RepoIdentityStatements.lock) *>
        session.option(RepoIdentityStatements.byGheId)(gheId).flatMap {
          case None                                      => IO.pure(None)
          case Some(known) if sameName(known, org, name) =>
            IO.pure(Some(Followed.Unchanged(known)))
          case Some(known) =>
            session.option(RepoIdentityStatements.byName)((org, name)).flatMap {
              case Some(_) => IO.pure(Some(Followed.NameTaken(known)))
              case None    =>
                session
                  .execute(RepoIdentityStatements.rename)((org, name, known.id))
                  .as(Some(Followed.Renamed(known.id, known.fullName, s"$org/$name")))
            }
        }
    }

  private def sameName(known: KnownRepo, org: String, name: String): Boolean =
    known.org.equalsIgnoreCase(org) && known.name.equalsIgnoreCase(name)

  private def refresh(id: RepoId, repo: RepoCoordinates, gheId: GheRepoId): IO[RepoId] =
    session
      .execute(RepoIdentityStatements.refresh)((repo.defaultBranch, repo.visibility, gheId, id))
      .as(id)

  private def rename(id: RepoId, repo: RepoCoordinates): IO[Unit] =
    session.execute(RepoIdentityStatements.rename)((repo.org, repo.name, id)).void

  /** Takes a row off its name, because GHE now gives that name to another repository.
    *
    * The row is hidden and filed under a name no repository can have, since Horizon does
    * not know what GHE calls it now, if it still exists. Its own next upload, or a webhook
    * delivery about it, finds it by id and gives it its name back. Nothing is deleted: a
    * retired row's releases may be exactly what other repositories resolve into.
    */
  private def retire(id: RepoId): IO[Unit] =
    session.execute(RepoIdentityStatements.retire)(id).void

  private def handOverTokens(from: RepoId, to: RepoId): IO[Unit] =
    session.execute(RepoIdentityStatements.copyTokens)((to, from)) *>
      session.execute(RepoIdentityStatements.dropTokens)(from).void
}

object RepoIdentity {

  /** What a retired row's name ends in, followed by the row's id. `~` cannot occur in a
    * GHE repository name, so no upload, webhook delivery or grant can ever name the row.
    */
  val RetiredMarker: String = "~retired-"

  def sql(session: Session[IO]): RepoIdentity = new RepoIdentity(session)
}

private object RepoIdentityStatements {

  /** One identity change at a time, for the length of its transaction. Uploads are rare
    * and this is a handful of statements, so one lock is cheaper than reasoning about two
    * handshakes that read the same names and ids and then both write.
    */
  val lock: Query[Void, Int] =
    sql"SELECT 1 FROM pg_advisory_xact_lock(4857023)".query(int4)

  val byGheId: Query[GheRepoId, KnownRepo] =
    sql"""SELECT id, ghe_org, ghe_name FROM repo WHERE ghe_repo_id = ${Codecs.gheRepoId}"""
      .query(Codecs.repoId *: text *: text)
      .to[KnownRepo]

  val byName: Query[(String, String), (RepoId, Option[GheRepoId])] =
    sql"""SELECT id, ghe_repo_id FROM repo
           WHERE lower(ghe_org) = lower($text) AND lower(ghe_name) = lower($text)"""
      .query(Codecs.repoId *: Codecs.gheRepoId.opt)

  val refresh: Command[(String, Visibility, GheRepoId, RepoId)] =
    sql"""UPDATE repo
             SET default_branch = $text,
                 visibility = ${Codecs.visibility},
                 ghe_repo_id = ${Codecs.gheRepoId}
           WHERE id = ${Codecs.repoId}""".command

  val rename: Command[(String, String, RepoId)] =
    sql"""UPDATE repo SET ghe_org = $text, ghe_name = $text WHERE id = ${Codecs.repoId}""".command

  val retire: Command[RepoId] =
    sql"""UPDATE repo
             SET ghe_name = ghe_name || '#${RepoIdentity.RetiredMarker}' || id,
                 visibility = 'private'
           WHERE id = ${Codecs.repoId}""".command

  val copyTokens: Command[(RepoId, RepoId)] =
    sql"""INSERT INTO upload_token_repo (upload_token_id, repo_id)
          SELECT upload_token_id, ${Codecs.repoId} FROM upload_token_repo
           WHERE repo_id = ${Codecs.repoId}
          ON CONFLICT DO NOTHING""".command

  val dropTokens: Command[RepoId] =
    sql"""DELETE FROM upload_token_repo WHERE repo_id = ${Codecs.repoId}""".command

  private val coordinates: Encoder[RepoCoordinates] =
    (text *: text *: text *: Codecs.visibility *: Codecs.gheRepoId.opt).contramap { repo =>
      (repo.org, repo.name, repo.defaultBranch, repo.visibility, repo.gheId)
    }

  val insert: Query[RepoCoordinates, RepoId] =
    sql"""INSERT INTO repo (ghe_org, ghe_name, default_branch, visibility, ghe_repo_id)
          VALUES ($coordinates)
          RETURNING id""".query(Codecs.repoId)

  /** `ON CONFLICT` names the expressions of `repo_ghe_identity`, the case-insensitive
    * unique index — so a repository renamed only in its casing updates rather than
    * duplicating (see the migration for why a duplicate repo row is a correctness bug).
    * The row keeps whatever GHE id it has.
    */
  val upsertByName: Query[RepoCoordinates, RepoId] =
    sql"""INSERT INTO repo (ghe_org, ghe_name, default_branch, visibility, ghe_repo_id)
          VALUES ($coordinates)
          ON CONFLICT (lower(ghe_org), lower(ghe_name)) DO UPDATE
            SET default_branch = EXCLUDED.default_branch,
                visibility = EXCLUDED.visibility
          RETURNING id""".query(Codecs.repoId)

  /** The `DO UPDATE` writes nothing new; it is there because `DO NOTHING` returns no row
    * for a repository that already exists.
    */
  val resolveByName: Query[RepoCoordinates, RepoId] =
    sql"""INSERT INTO repo (ghe_org, ghe_name, default_branch, visibility, ghe_repo_id)
          VALUES ($coordinates)
          ON CONFLICT (lower(ghe_org), lower(ghe_name)) DO UPDATE
            SET default_branch = repo.default_branch
          RETURNING id""".query(Codecs.repoId)
}
