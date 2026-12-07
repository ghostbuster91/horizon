package horizon.api.http

import io.circe.Json
import org.http4s.dsl.Http4sDsl
import org.http4s.headers.{`Cache-Control`, `Content-Type`}
import org.http4s.{CacheDirective, HttpRoutes, MediaType, Uri}
import zio.Task
import zio.interop.catz.*

import horizon.queries.PersistedQuery

/** `GET /api/persisted-queries` (ADR 0042): the hash of every query the api registered, by
  * operation name, `{"queries": {"<operationName>": "<sha-256>", …}}`.
  *
  * It is how the web clients (the browser extension, the admin panel) learn the hash they
  * send a query by, so the api's own `PersistedQuery.hash` is the only digest there is and
  * a client never computes one. A name missing here is a query this api does not have: the
  * client is newer than the server.
  *
  * Asked without credentials. A query's text is the client's own, and the store answers no
  * hash but these anyway, so the list tells nobody anything they could use. Whether a
  * caller may run a query is still each resolver's question.
  */
object PersistedQueryRoutes {

  private val dsl = Http4sDsl[Task]
  import dsl.*

  /** A deploy may add queries, so a client should ask again rather than keep a stale list. */
  private val Revalidate: `Cache-Control` = `Cache-Control`(CacheDirective.`no-cache`())

  def routes(queries: List[PersistedQuery]): HttpRoutes[Task] = {
    val body = Json
      .obj(
        "queries" -> Json.obj(
          queries.map(query => query.operationName -> Json.fromString(query.hash))*
        )
      )
      .noSpaces
    val path = Uri.Path.unsafeFromString(PersistedQuery.CatalogPath)
    HttpRoutes.of[Task] {
      case request @ GET -> _ if request.uri.path == path =>
        Ok(body, `Content-Type`(MediaType.application.json), Revalidate)
    }
  }
}
