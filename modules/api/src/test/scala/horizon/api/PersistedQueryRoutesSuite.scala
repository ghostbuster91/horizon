package horizon.api

import cats.effect.IO
import io.circe.parser.decode
import org.http4s.server.Router
import org.http4s.{Method, Request, Status, Uri}
import weaver.SimpleIOSuite
import zio.Task
import zio.interop.catz.*

import horizon.api.CrossRepoIngest.runZio
import horizon.api.http.PersistedQueryRoutes
import horizon.queries.PersistedQuery

/** ADR 0042: the web clients take each query's hash from the api, so the list has to be
  * exactly what the api registered, under names that pick one query each.
  */
object PersistedQueryRoutesSuite extends SimpleIOSuite {

  /** Mounted the way `Main` mounts it, asked without any credential. */
  private def get(path: String): IO[(Status, Map[String, String], String)] =
    runZio {
      val routes = Router("/" -> PersistedQueryRoutes.routes(Main.RegisteredQueries)).orNotFound
      routes.run(Request[Task](Method.GET, Uri.unsafeFromString(path))).flatMap { response =>
        response.bodyText.compile.string.map { body =>
          val headers =
            response.headers.headers.map(h => h.name.toString.toLowerCase -> h.value).toMap
          (response.status, headers, body)
        }
      }
    }

  test("anyone gets every registered query's hash, by its name, as the api computed it") {
    for {
      (status, headers, body) <- get(PersistedQuery.CatalogPath)
    } yield {
      val listed = decode[Map[String, Map[String, String]]](body).toOption.flatMap(_.get("queries"))
      expect.all(
        status == Status.Ok,
        headers.get("content-type").exists(_.startsWith("application/json")),
        headers.get("cache-control") == Some("no-cache"),
        listed == Some(Main.RegisteredQueries.map(q => q.operationName -> q.hash).toMap),
        // Every hash the list gives is one the persisted-query store answers.
        listed.exists(_.values.forall(Main.PersistedQueries.contains))
      )
    }
  }

  pureTest("no name stands for two queries, or a client could be given the wrong one") {
    val byName = Main.RegisteredQueries.groupBy(_.operationName)
    expect(byName.forall((_, queries) => queries.size == 1))
  }
}
