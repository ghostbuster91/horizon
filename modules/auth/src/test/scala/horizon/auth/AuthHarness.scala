package horizon.auth

import cats.effect.IO
import scodec.bits.ByteVector
import skunk.Session

import horizon.db.{Rows, Sessions, TestPostgres}
import horizon.scip.RepoId

/** A migrated database and a fixed [[TokenCipher]], for the suites that need Postgres —
  * the same role `IngestHarness` plays for `modules/ingest`. `Rows` (from `db`'s own test
  * sources, reached through the `test->test` dependency edge) is what every other schema
  * suite already uses to insert a bare `repo` row, so `UploadTokensSuite` reuses it rather
  * than inventing a second way to do the same thing.
  */
final class AuthHarness(val database: TestPostgres.Database) {

  val cipher: TokenCipher =
    TokenCipher.instance(CipherKeys.fixed(ByteVector.fill(DataKey.Bytes.toLong)(42)))

  def withSession[A](use: Session[IO] => IO[A]): IO[A] =
    Sessions.single(database.config).use(use)

  def repo(org: String, name: String): IO[RepoId] =
    IO(RepoId(database.withConnection(Rows(_).repo(org, name))))
}

object AuthHarness {
  def create(name: String): AuthHarness = new AuthHarness(TestPostgres.migrated(name))
}
