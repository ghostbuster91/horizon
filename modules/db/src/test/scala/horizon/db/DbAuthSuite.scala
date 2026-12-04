package horizon.db

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

import cats.effect.{IO, Ref}
import skunk.codec.all.*
import skunk.implicits.*
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import weaver.SimpleIOSuite

import horizon.db.TestPostgres.TlsServer

/** How Horizon signs in to Postgres. RDS IAM authentication cannot be run here: what can
  * is that a token is the one RDS expects, and that it reaches the server the way a
  * password does, made fresh for every new connection.
  */
object DbAuthSuite extends SimpleIOSuite {

  private val server = TestPostgres.tlsOnly("db_auth")

  private val whoAmI = sql"SELECT current_user::text".query(text)

  test("an IAM token is a SigV4-presigned connect request for this host, user and region") {
    val config = DbConfig(
      "horizon.abc123.eu-west-1.rds.amazonaws.com",
      5432,
      "horizon",
      "horizon_app",
      DbAuth.Iam("eu-west-1"),
      DbTls.VerifyFull(None)
    )
    val credentials =
      StaticCredentialsProvider.create(AwsBasicCredentials.create("AKIDEXAMPLE", "secret"))
    DbPasswords.iam(config, "eu-west-1", credentials).next.map { token =>
      val decoded = token.map(URLDecoder.decode(_, StandardCharsets.UTF_8)).getOrElse("")
      expect(decoded.startsWith(s"${config.host}:5432/?"), decoded) and
        expect(decoded.contains("Action=connect"), decoded) and
        expect(decoded.contains("DBUser=horizon_app"), decoded) and
        expect(decoded.contains("X-Amz-Expires=900"), decoded) and
        expect(
          decoded.matches(".*X-Amz-Credential=AKIDEXAMPLE/\\d{8}/eu-west-1/rds-db/aws4_request.*"),
          decoded
        ) and
        expect(!decoded.contains("https://"), decoded)
    }
  }

  test("the password reaches the server, by Skunk and by JDBC") {
    val config = server.withPassword(DbAuth.Password(TlsServer.Password))
    for {
      user    <- Sessions.single(config).use(_.unique(whoAmI))
      applied <- Migrations.run(config).attempt
    } yield expect.same(TlsServer.PasswordUser, user) and expect(applied.isRight, applied.toString)
  }

  test("a wrong password is refused") {
    Sessions
      .single(server.withPassword(DbAuth.Password("wrong")))
      .use(_.unique(whoAmI))
      .attempt
      .map(result => expect(result.isLeft, result.toString))
  }

  test("each new connection asks for a password, and a reused one does not") {
    val config = server.withPassword(DbAuth.Trust)
    for {
      asked   <- Ref.of[IO, Int](0)
      counting = new DbPasswords[IO] {
                   def next: IO[Option[String]] = asked.update(_ + 1).as(Some(TlsServer.Password))
                 }
      counts <- Sessions.withPasswords(config, counting).use { pool =>
                  for {
                    // One session held while a second is taken: two connections.
                    _        <- pool.use(_ => pool.use(_.unique(whoAmI)))
                    afterTwo <- asked.get
                    // One at a time, after: an idle connection is reused.
                    _     <- pool.use(_.unique(whoAmI))
                    _     <- pool.use(_.unique(whoAmI))
                    after <- asked.get
                  } yield (afterTwo, after)
                }
    } yield expect.same((2, 2), counts)
  }
}
