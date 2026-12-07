package horizon.browser

import cats.effect.{IO, Ref}
import io.circe.Json
import weaver.SimpleIOSuite

import horizon.queries.{BrowserQueries, LspQueries}

/** ADR 0042: a query goes by the hash Horizon lists for it, asked once per Horizon, and
  * asked again only for a query the list did not have.
  */
object QueryHashesSuite extends SimpleIOSuite {

  private val horizon: Origin = Origin.parse("https://horizon.example.com").toOption.get
  private val other: Origin   = Origin.parse("https://other.example.com").toOption.get

  private def catalog(names: String*): Json =
    Json.obj("queries" -> Json.obj(names.map(name => name -> Json.fromString(s"hash-$name"))*))

  /** The hashes, over a fetch that answers `answers` in turn and counts its calls. */
  private def counting(answers: Either[String, Json]*): IO[(QueryHashes, Ref[IO, Int])] =
    Ref[IO].of(0).flatMap { calls =>
      Ref[IO].of(answers.toList).flatMap { left =>
        val fetch = (_: Origin) =>
          calls.update(_ + 1) >> left.modify {
            case next :: rest => (rest, next)
            case Nil          => (Nil, Left("asked too often"))
          }
        QueryHashes.in(fetch).to[IO].map(_ -> calls)
      }
    }

  test("a Horizon's list is asked for once, and kept for every query on it") {
    val listed = catalog(LspQueries.Viewer.operationName, BrowserQueries.Occurrences.operationName)
    for {
      (hashes, calls) <- counting(Right(listed), Right(listed))
      viewer          <- hashes.of(horizon, LspQueries.Viewer)
      occurrences     <- hashes.of(horizon, BrowserQueries.Occurrences)
      once            <- calls.get
      elsewhere       <- hashes.of(other, LspQueries.Viewer)
      twice           <- calls.get
    } yield expect.all(
      viewer == Right("hash-Viewer"),
      occurrences == Right("hash-BrowserOccurrences"),
      once == 1,
      elsewhere == Right("hash-Viewer"),
      twice == 2
    )
  }

  test("a query the list lacks asks again, and is a Horizon to upgrade if still missing") {
    for {
      (hashes, calls) <- counting(
                           Right(catalog("Viewer")),
                           Right(catalog("Viewer")),
                           Right(catalog("Viewer", "BrowserOccurrences"))
                         )
      _       <- hashes.of(horizon, LspQueries.Viewer)
      missing <- hashes.of(horizon, BrowserQueries.Occurrences)
      found   <- hashes.of(horizon, BrowserQueries.Occurrences)
      asked   <- calls.get
    } yield expect.all(
      missing.left.exists(_.contains("needs upgrading")),
      found == Right("hash-BrowserOccurrences"),
      asked == 3
    )
  }

  test("a Horizon that cannot answer says why, and is asked again next time") {
    for {
      (hashes, calls) <- counting(Left("Horizon answered 502"), Right(catalog("Viewer")))
      failed          <- hashes.of(horizon, LspQueries.Viewer)
      recovered       <- hashes.of(horizon, LspQueries.Viewer)
      unreadable      <- IO.pure(QueryHashes.hashesIn(Json.obj("nope" -> Json.True)))
      asked           <- calls.get
    } yield expect.all(
      failed == Left("Horizon answered 502"),
      recovered == Right("hash-Viewer"),
      unreadable.isLeft,
      asked == 2
    )
  }
}
