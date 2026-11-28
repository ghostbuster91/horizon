package horizon.auth

import skunk.codec.all.*
import skunk.implicits.*
import weaver.SimpleIOSuite

object AppUsersSuite extends SimpleIOSuite {

  private val loginOf =
    sql"SELECT ghe_login FROM app_user WHERE id = ${AuthCodecs.userId}".query(text)

  test("upserting the same GHE user id twice returns the same row") {
    val harness = AuthHarness.create("app_users_idempotent")
    harness.withSession { session =>
      val users = AppUsers.sql(session)
      for {
        first  <- users.upsert(101L, "octocat")
        second <- users.upsert(101L, "octocat")
      } yield expect.same(first, second)
    }
  }

  test("a later login refreshes the stored login name") {
    val harness = AuthHarness.create("app_users_rename")
    harness.withSession { session =>
      val users = AppUsers.sql(session)
      for {
        id    <- users.upsert(202L, "old-name")
        _     <- users.upsert(202L, "new-name")
        login <- session.unique(loginOf)(id)
      } yield expect.same("new-name", login)
    }
  }

  test("different GHE users get different rows") {
    val harness = AuthHarness.create("app_users_distinct")
    harness.withSession { session =>
      val users = AppUsers.sql(session)
      for {
        a <- users.upsert(303L, "alice")
        b <- users.upsert(404L, "bob")
      } yield expect(a != b)
    }
  }
}
