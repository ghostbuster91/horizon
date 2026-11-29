package horizon.auth

import scala.concurrent.duration.*

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import org.http4s.client.Client
import org.http4s.{Response, Status, Uri}
import weaver.SimpleIOSuite

object JwksSourceSuite extends SimpleIOSuite {

  private val jwksUri: Uri = Uri.unsafeFromString("https://ghe.example.com/.well-known/jwks")

  private def jwksJson(kid: String): String = {
    val key = new RSAKeyGenerator(2048).keyID(kid).generate().toPublicJWK
    new JWKSet(key).toString
  }

  private def cannedClient(body: IO[String]): Client[IO] =
    Client[IO] { _ =>
      Resource.eval(body.map(text => Response[IO](Status.Ok).withEntity(text)))
    }

  test("current caches the fetched JWKSet for the configured TTL") {
    val payload = jwksJson("k1")
    for {
      fetches <- Ref.of[IO, Int](0)
      client   = cannedClient(fetches.update(_ + 1).as(payload))
      source  <- JwksSource.instance(client, jwksUri, ttl = 5.minutes)
      first   <- source.current
      second  <- source.current
      count   <- fetches.get
    } yield expect.same(1, count) and
      expect(first.getKeyByKeyId("k1") != null) and
      expect(second.getKeyByKeyId("k1") != null)
  }

  test("concurrent cache misses coalesce into a single outbound HTTP fetch") {
    val payload = jwksJson("k-single")
    for {
      fetches <- Ref.of[IO, Int](0)
      started <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      client   = cannedClient(
                 fetches.update(_ + 1) *> started.complete(()).void *> release.get.as(payload)
               )
      source <- JwksSource.instance(client, jwksUri, ttl = 5.minutes)
      fiber  <- List.fill(8)(source.current).parSequence.start
      _      <- started.get
      _      <- IO.sleep(50.millis)
      _      <- release.complete(())
      sets   <- fiber.joinWithNever
      count  <- fetches.get
    } yield expect.same(1, count) and
      expect(sets.forall(_.getKeyByKeyId("k-single") != null))
  }

  test("canceling the winning single-flight fetch does not deadlock subsequent callers") {
    val payload = jwksJson("k-recovered")
    for {
      fetches <- Ref.of[IO, Int](0)
      started <- Deferred[IO, Unit]
      client   = cannedClient(
                 fetches.getAndUpdate(_ + 1).flatMap {
                   case 0 => started.complete(()) *> IO.never
                   case _ => IO.pure(payload)
                 }
               )
      source  <- JwksSource.instance(client, jwksUri, ttl = 5.minutes)
      winner  <- source.current.start
      _       <- started.get
      waiter  <- source.current.attempt.start
      _       <- IO.sleep(30.millis)
      _       <- winner.cancel
      waited  <- waiter.joinWithNever
      fetched <- source.current
      count   <- fetches.get
    } yield expect(waited.isLeft) and
      expect(fetched.getKeyByKeyId("k-recovered") != null) and
      expect.same(2, count)
  }

  test("forceRefresh respects the cooldown and refreshes once the cooldown allows it") {
    val firstBody  = jwksJson("k-old")
    val secondBody = jwksJson("k-new")
    for {
      fetches <- Ref.of[IO, Int](0)
      client   = cannedClient(
                 fetches.getAndUpdate(_ + 1).map(n => if n == 0 then firstBody else secondBody)
               )
      throttled <-
        JwksSource.instance(client, jwksUri, ttl = 5.minutes, forceRefreshCooldown = 1.minute)
      a  <- throttled.current
      b  <- throttled.forceRefresh
      c1 <- fetches.get

      immediate <-
        JwksSource.instance(client, jwksUri, ttl = 5.minutes, forceRefreshCooldown = Duration.Zero)
      _       <- immediate.current
      rotated <- immediate.forceRefresh
    } yield expect.same(1, c1) and
      expect(a.getKeyByKeyId("k-old") != null) and
      expect(b.getKeyByKeyId("k-old") != null) and
      expect(rotated.getKeyByKeyId("k-new") != null)
  }
}
