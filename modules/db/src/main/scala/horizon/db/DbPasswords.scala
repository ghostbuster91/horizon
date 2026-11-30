package horizon.db

import cats.effect.{IO, Resource}
import software.amazon.awssdk.auth.credentials.{AwsCredentialsProvider, DefaultCredentialsProvider}
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.rds.RdsUtilities

/** The password a new connection presents, asked for once per connection.
  *
  * Per connection rather than once at startup because an RDS IAM token expires 15 minutes
  * after it is made, and a pool opens connections for as long as the process runs. A token
  * only has to be valid when the connection is made: an open connection outlives it.
  */
trait DbPasswords[F[_]] {
  def next: F[Option[String]]
}

object DbPasswords {

  /** What [[DbConfig.auth]] says. */
  def instance(config: DbConfig): Resource[IO, DbPasswords[IO]] =
    config.auth match {
      case DbAuth.Trust           => Resource.pure(constant(None))
      case DbAuth.Password(value) => Resource.pure(constant(Some(value)))
      case DbAuth.Iam(region)     =>
        // The default chain, which on EC2 is the instance profile. It caches what it
        // fetched and refreshes it before it expires; closing it stops that.
        Resource
          .fromAutoCloseable(IO.blocking(DefaultCredentialsProvider.builder().build()))
          .map(iam(config, region, _))
    }

  private def constant(password: Option[String]): DbPasswords[IO] =
    new DbPasswords[IO] {
      def next: IO[Option[String]] = IO.pure(password)
    }

  /** A token is a presigned SigV4 request, made locally with no network call, except that
    * the credentials provider may have to fetch fresh credentials first: hence blocking.
    */
  private[db] def iam(
      config: DbConfig,
      region: String,
      credentials: AwsCredentialsProvider
  ): DbPasswords[IO] = {
    val utilities =
      RdsUtilities.builder().credentialsProvider(credentials).region(Region.of(region)).build()
    new DbPasswords[IO] {
      def next: IO[Option[String]] =
        IO.blocking(
          Some(
            utilities.generateAuthenticationToken { request =>
              val _ = request.hostname(config.host).port(config.port).username(config.user)
            }
          )
        )
    }
  }
}
