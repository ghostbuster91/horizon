package horizon.api.http

import caliban.interop.tapir.HttpInterpreter
import caliban.{GraphQLInterpreter, Http4sAdapter}
import org.http4s.HttpRoutes
import zio.interop.catz.*
import zio.{Task, ZIO}

import horizon.api.{AppResources, Env, GraphQLApi, ViewerContext}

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

  def build(resources: AppResources, env: Env, apiPath: String): Task[Mounted] =
    for {
      api         <- GraphQLApi.build(env)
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
    Mounted(graphqlRoute, Http4sAdapter.makeGraphiqlService[Task](s"/$apiPath"))
  }
}
