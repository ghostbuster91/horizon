package horizon.api.http

import caliban.interop.tapir.HttpInterpreter
import caliban.{GraphQLInterpreter, Http4sAdapter}
import cats.data.{Kleisli, OptionT}
import cats.effect.IO
import org.http4s.dsl.Http4sDsl
import org.http4s.headers.Location
import org.http4s.{HttpRoutes, Request, Uri}
import scodec.bits.ByteVector
import zio.interop.catz.*
import zio.{Task, ZIO}

import horizon.api.{
  AdHocRateLimiter,
  AppResources,
  Env,
  GraphQLApi,
  RateLimiter,
  RequestIdentity,
  ViewerContext
}

/** Spec §6's schema, as the two routes `Http4sAdapter` builds directly from a
  * `GraphQLInterpreter` — mounted under `/api/graphql` and `/graphiql` by
  * [[horizon.api.Main]]'s `Router`, which is also where the path GraphiQL posts back to is
  * decided, so it is passed in here rather than hard-coded on both ends independently.
  *
  * The interpreter is built once, holding `R = ViewerContext`;
  * `provideSomeLayerFromRequest` is what turns the one incoming request's cookies/headers
  * into that environment before Caliban ever executes a field ([[ViewerLayer]]).
  */
object GraphQLRoutes {

  val DefaultApiPath: String = "api/graphql"

  final case class Mounted(graphql: HttpRoutes[Task], graphiql: HttpRoutes[Task])

  private val dsl = Http4sDsl[Task]
  import dsl.*

  def build(
      resources: AppResources,
      env: Env,
      apiPath: String,
      persistedQueries: Map[String, String] = Map.empty,
      adHocRateLimiter: AdHocRateLimiter[IO] = AdHocRateLimiter.unlimited,
      bearerRateLimiter: RateLimiter[IO, ByteVector] = RateLimiter.unlimited
  ): Task[Mounted] =
    for {
      api         <- GraphQLApi.build(env, persistedQueries, adHocRateLimiter, bearerRateLimiter)
      interpreter <- ZIO.fromEither(api.interpreterEither)
    } yield mount(interpreter, resources, apiPath)

  private def mount(
      interpreter: GraphQLInterpreter[ViewerContext, caliban.CalibanError],
      resources: AppResources,
      apiPath: String
  ): Mounted = {
    val zioRoute: HttpRoutes[[A] =>> zio.RIO[ViewerContext, A]] =
      Http4sAdapter.makeHttpService(HttpInterpreter(interpreter))
    val graphqlRoute: HttpRoutes[Task] =
      Http4sAdapter.provideSomeLayerFromRequest[Any, ViewerContext](
        zioRoute,
        request => ViewerLayer.fromRequest(request, resources)
      )
    val rawGraphiql                     = Http4sAdapter.makeGraphiqlService[Task](s"/$apiPath")
    val gatedGraphiql: HttpRoutes[Task] = Kleisli { (request: Request[Task]) =>
      OptionT.liftF(ViewerLayer.resolve(request, resources)).flatMap { viewer =>
        viewer.identity match {
          case RequestIdentity.Human(_) => rawGraphiql(request)
          case _                        => OptionT.liftF(TemporaryRedirect(Location(Uri.unsafeFromString("/login"))))
        }
      }
    }
    Mounted(graphqlRoute, gatedGraphiql)
  }
}
