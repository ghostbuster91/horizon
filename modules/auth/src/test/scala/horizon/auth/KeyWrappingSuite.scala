package horizon.auth

import java.net.URI
import java.util.Base64

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import com.comcast.ip4s.*
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import org.http4s.dsl.io.*
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.headers.`Content-Type`
import org.http4s.{HttpApp, MediaType, Response}
import org.typelevel.ci.*
import scodec.bits.ByteVector
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.kms.KmsClient
import weaver.SimpleIOSuite

/** ADR 0024's two masters.
  *
  * The local one is tested for what it is. AWS KMS cannot be run here, so its adapter is
  * tested for what it says on the wire: the real SDK client is pointed at a server that
  * speaks KMS's JSON protocol for the two calls Horizon makes, and that, like KMS, unwraps
  * a data key only under the key and the encryption context it was wrapped with. Whether
  * KMS itself accepts those calls is for the first real deployment to show.
  */
object KeyWrappingSuite extends SimpleIOSuite {

  private def masterKey(seed: Byte): DataKey =
    DataKey.fromBytes(ByteVector.fill(DataKey.Bytes.toLong)(seed)).toOption.get

  private def local(seed: Byte): KeyWrapping[IO] = KeyWrapping.local(masterKey(seed), "local:test")

  test("a local master unwraps the data key it wrapped, and each data key is new") {
    val master = local(1)
    for {
      first     <- master.generate
      second    <- master.generate
      unwrapped <- master.unwrap(first.wrapped)
    } yield expect.all(
      unwrapped.bytes == first.key.bytes,
      first.key.bytes != second.key.bytes,
      first.key.bytes.size == DataKey.Bytes.toLong,
      !first.wrapped.containsSlice(first.key.bytes)
    )
  }

  test("a local master refuses what another key wrapped, and what was changed since") {
    for {
      generated <- local(1).generate
      wrapped    = generated.wrapped
      foreign   <- local(2).unwrap(wrapped).attempt
      tampered  <-
        local(1).unwrap(wrapped.update(wrapped.size - 1, (wrapped.last ^ 1).toByte)).attempt
      truncated <- local(1).unwrap(wrapped.take(8)).attempt
    } yield expect.all(foreign.isLeft, tampered.isLeft, truncated.isLeft)
  }

  private val KeyId  = "alias/horizon-session-cipher"
  private val KeyArn =
    "arn:aws:kms:eu-central-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab"

  private final case class Call(target: String, body: Json)

  private def base64(bytes: ByteVector): String = Base64.getEncoder.encodeToString(bytes.toArray)

  private def kmsJson(status: org.http4s.Status, body: Json): Response[IO] =
    Response[IO](status)
      .withEntity(body.noSpaces)
      .withContentType(`Content-Type`(MediaType.unsafeParse("application/x-amz-json-1.1")))

  private def refusal(kind: String): Response[IO] =
    kmsJson(BadRequest, Json.obj("__type" -> kind.asJson, "message" -> kind.asJson))

  /** `GenerateDataKey` and `Decrypt`, as KMS answers them. A "ciphertext blob" here is the
    * request that made it, so `Decrypt` can hold the caller to the same key and context.
    */
  private def kms(calls: Ref[IO, List[Call]]): HttpApp[IO] =
    HttpApp[IO] { request =>
      val target = request.headers.get(ci"X-Amz-Target").map(_.head.value).getOrElse("")
      request.as[String].map(parse(_).getOrElse(Json.Null)).flatMap { body =>
        val keyId   = body.hcursor.get[String]("KeyId").toOption
        val context = body.hcursor.downField("EncryptionContext").focus.getOrElse(Json.Null)
        calls.update(_ :+ Call(target, body)) *> (target match {
          case "TrentService.GenerateDataKey" if keyId.contains(KeyId) =>
            RandomTokens.bytes(32).map { plaintext =>
              val blob = Json.obj("context" -> context, "plaintext" -> base64(plaintext).asJson)
              kmsJson(
                Ok,
                Json.obj(
                  "KeyId"          -> KeyArn.asJson,
                  "Plaintext"      -> base64(plaintext).asJson,
                  "CiphertextBlob" -> base64(
                    ByteVector.view(blob.noSpaces.getBytes("UTF-8"))
                  ).asJson
                )
              )
            }
          case "TrentService.Decrypt" if keyId.contains(KeyId) =>
            val blob = body.hcursor
              .get[String]("CiphertextBlob")
              .toOption
              .flatMap(encoded => ByteVector.fromBase64(encoded))
              .flatMap(bytes => bytes.decodeUtf8.toOption)
              .flatMap(parse(_).toOption)
            IO.pure(blob match {
              case Some(wrapped) if wrapped.hcursor.downField("context").focus.contains(context) =>
                kmsJson(
                  Ok,
                  Json.obj(
                    "KeyId"     -> KeyArn.asJson,
                    "Plaintext" -> wrapped.hcursor.get[String]("plaintext").getOrElse("").asJson
                  )
                )
              case _ => refusal("InvalidCiphertextException")
            })
          case _ => IO.pure(refusal("NotFoundException"))
        })
      }
    }

  /** The SDK's own client, as [[KeyWrapping.instance]] builds it, but for this server. */
  private def awsKms(keyId: String): Resource[IO, (KeyWrapping[IO], IO[List[Call]])] =
    for {
      calls  <- Resource.eval(Ref.of[IO, List[Call]](Nil))
      server <- EmberServerBuilder
                  .default[IO]
                  .withHost(ipv4"127.0.0.1")
                  .withPort(port"0")
                  .withHttpApp(kms(calls))
                  .build
      client <- Resource.fromAutoCloseable(IO.blocking {
                  KmsClient
                    .builder()
                    .endpointOverride(URI.create(s"http://127.0.0.1:${server.address.getPort}"))
                    .region(Region.EU_CENTRAL_1)
                    .credentialsProvider(
                      StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"))
                    )
                    .build()
                })
    } yield (KeyWrapping.awsKms(client, keyId, s"aws-kms:$keyId"), calls.get)

  test("KMS is asked for an AES-256 data key under the configured key, and unwraps it again") {
    awsKms(KeyId).use { (master, calls) =>
      for {
        generated <- master.generate
        unwrapped <- master.unwrap(generated.wrapped)
        seen      <- calls
      } yield {
        val context = Json.obj("horizon:purpose" -> "session-cipher-key".asJson)
        expect.all(
          unwrapped.bytes == generated.key.bytes,
          generated.key.bytes.size == DataKey.Bytes.toLong,
          seen.map(_.target) == List("TrentService.GenerateDataKey", "TrentService.Decrypt"),
          seen.forall(_.body.hcursor.get[String]("KeyId") == Right(KeyId)),
          // The same context on both: KMS refuses a Decrypt whose context differs from
          // the one the key was wrapped with, and that would only show at the next start.
          seen.forall(_.body.hcursor.downField("EncryptionContext").focus.contains(context)),
          seen.head.body.hcursor.get[String]("KeySpec") == Right("AES_256"),
          seen.last.body.hcursor.get[String]("CiphertextBlob") == Right(base64(generated.wrapped))
        )
      }
    }
  }

  test("a blob KMS refuses fails the unwrap, and so does a key KMS does not know") {
    (awsKms(KeyId), awsKms("alias/another-key")).tupled.use { case ((master, _), (unknown, _)) =>
      for {
        garbage  <- master.unwrap(ByteVector.fill(40)(3)).attempt
        notFound <- unknown.generate.attempt
      } yield expect.all(garbage.isLeft, notFound.isLeft)
    }
  }
}
