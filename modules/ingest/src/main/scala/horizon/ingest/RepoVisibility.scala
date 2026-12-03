package horizon.ingest

import cats.effect.IO
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import horizon.db.{Codecs, Visibility}

/** A repository whose recorded visibility [[RepoVisibility]] changed. */
final case class VisibilityChange(repository: String, from: Visibility, to: Visibility)

/** What GHE's webhook may do to `repo.visibility` between uploads (ADR 0021).
  *
  * It can only hide. An upload is what records GHE's answer in either direction (ADR 0018,
  * `SnapshotWriter.upsertRepo`), because it brings that answer from a source it cannot
  * forge or replay; a webhook delivery is a signed body with no nonce. Whatever is done
  * with one, the result is a repository shown to fewer people until its next upload.
  */
final class RepoVisibility private (session: Session[IO]) {

  /** GHE says `org/name` is `visibility` now. Recorded only if that is more hidden than
    * what Horizon has, in which case the change is returned; `None` covers a repository
    * Horizon never indexed, one already that hidden, and an answer that would expose it.
    */
  def tighten(org: String, name: String, visibility: Visibility): IO[Option[VisibilityChange]] =
    session
      .option(RepoVisibilityStatements.tighten)((org, name, visibility, visibility))
      .map(_.map((repository, from) => VisibilityChange(repository, from, visibility)))

  /** `org/name` no longer names the repository Horizon indexed under it: GHE deleted it,
    * renamed it, or moved it to another owner. Nobody's GHE grants name it any more, so
    * `private` hides it from everyone.
    */
  def hide(org: String, name: String): IO[Option[VisibilityChange]] =
    tighten(org, name, Visibility.Private)
}

object RepoVisibility {

  /** From the most visible to the most hidden. Spelled out rather than taken from the
    * enum's declaration order, which nothing else depends on.
    */
  val LeastToMostHidden: List[Visibility] =
    List(Visibility.Public, Visibility.Internal, Visibility.Private)

  def sql(session: Session[IO]): RepoVisibility = new RepoVisibility(session)
}

private object RepoVisibilityStatements {

  /** A constant built from the enum's wire names, never from input. */
  private val ranks: String =
    RepoVisibility.LeastToMostHidden.map(v => s"'${v.wireName}'").mkString("ARRAY[", ", ", "]")

  private val changed: Decoder[(String, Visibility)] = text *: Codecs.visibility

  /** The row is locked before it is compared, so two deliveries for one repository cannot
    * both read the old visibility and the later, looser one win.
    */
  val tighten: Query[(String, String, Visibility, Visibility), (String, Visibility)] =
    sql"""WITH target AS (
            SELECT id, visibility
              FROM repo
             WHERE lower(ghe_org) = lower($text) AND lower(ghe_name) = lower($text)
               FOR UPDATE
          )
          UPDATE repo
             SET visibility = ${Codecs.visibility}
            FROM target
           WHERE repo.id = target.id
             AND array_position(#$ranks, target.visibility)
               < array_position(#$ranks, ${Codecs.visibility})
          RETURNING repo.ghe_org || '/' || repo.ghe_name, target.visibility"""
      .query(changed)
}
