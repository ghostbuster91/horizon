package horizon.browser

import scala.scalajs.js

import cats.effect.{IO, Ref, SyncIO}
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.parse
import org.scalajs.dom

import horizon.queries.PersistedQuery

/** The hash each Horizon registered a query by, as it lists them (`PersistedQuery
  * .CatalogPath`, ADR 0042), kept per Horizon for as long as the background lives. The
  * extension never computes a hash: the api's is the only one there is.
  *
  * A query a Horizon did not list sends for the list again, once per request, since the
  * Horizon may have been upgraded since; still missing, it is a Horizon older than the
  * extension.
  */
final class QueryHashes private (
    known: Ref[IO, Map[Origin, Map[String, String]]],
    fetch: Origin => IO[Either[String, Json]]
) {

  def of(horizon: Origin, query: PersistedQuery): IO[Either[String, String]] =
    known.get.map(_.get(horizon).flatMap(_.get(query.operationName))).flatMap {
      case Some(hash) => IO.pure(Right(hash))
      case None       =>
        refresh(horizon).map(
          _.flatMap(
            _.get(query.operationName).toRight(
              s"Horizon at $horizon does not know this extension's queries: it needs upgrading"
            )
          )
        )
    }

  private def refresh(horizon: Origin): IO[Either[String, Map[String, String]]] =
    fetch(horizon).map(_.flatMap(QueryHashes.hashesIn)).flatTap {
      case Right(hashes) => known.update(_.updated(horizon, hashes))
      case Left(_)       => IO.unit
    }
}

object QueryHashes {

  /** `fetch` answers with a Horizon's list, or why it could not. */
  def in(fetch: Origin => IO[Either[String, Json]]): SyncIO[QueryHashes] =
    Ref.in[SyncIO, IO, Map[Origin, Map[String, String]]](Map.empty).map(new QueryHashes(_, fetch))

  /** Asked of Horizon itself, without credentials: the list is the same for everyone. */
  val live: SyncIO[QueryHashes] = in(horizon =>
    IO.fromPromise(IO(dom.fetch(s"$horizon${PersistedQuery.CatalogPath}", request)))
      .flatMap { response =>
        IO.fromPromise(IO(response.text())).map { text =>
          if response.status == 404 then
            Left(s"Horizon at $horizon does not list its queries: it needs upgrading")
          else if !response.ok then Left(s"Horizon answered ${response.status}: ${text.take(300)}")
          else parse(text).leftMap(_ => "Horizon answered with something that is not JSON")
        }
      }
      .handleError(error => Left(s"Horizon at $horizon could not be reached: $error"))
  )

  private[browser] def hashesIn(catalog: Json): Either[String, Map[String, String]] =
    catalog.hcursor
      .get[Map[String, String]]("queries")
      .leftMap(_ => "Horizon's list of queries is unreadable")

  private val request: dom.RequestInit =
    new dom.RequestInit {
      method = dom.HttpMethod.GET
      headers = js.Dictionary("Accept" -> "application/json")
      credentials = dom.RequestCredentials.omit
    }
}
