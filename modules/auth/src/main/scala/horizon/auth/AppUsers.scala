package horizon.auth

import cats.effect.IO
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

/** `app_user`: one row per GHE account that has completed the OAuth flow, keyed by GHE's
  * own numeric user id so a GHE username change doesn't create a second row.
  */
final class AppUsers private (session: Session[IO]) {

  /** Creates the row on first login; on every later login, refreshes `ghe_login` in case
    * the account was renamed since — cheap, and the alternative (a stale login) is
    * confusing with no upside.
    */
  def upsert(gheUserId: Long, gheLogin: String): IO[UserId] =
    session.unique(AppUsersStatements.upsert)((gheUserId, gheLogin))
}

object AppUsers {
  def sql(session: Session[IO]): AppUsers = new AppUsers(session)
}

private object AppUsersStatements {

  val upsert: Query[(Long, String), UserId] =
    sql"""INSERT INTO app_user (ghe_user_id, ghe_login) VALUES ($int8, $text)
          ON CONFLICT (ghe_user_id) DO UPDATE SET ghe_login = excluded.ghe_login
          RETURNING id""".query(AuthCodecs.userId)
}
