package horizon.objects

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.util.UUID

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import scodec.bits.ByteVector
import software.amazon.awssdk.services.s3.model.{
  BucketLifecycleConfiguration,
  ExpirationStatus,
  LifecycleExpiration,
  LifecycleRule,
  LifecycleRuleFilter,
  PutBucketLifecycleConfigurationRequest
}
import weaver.IOSuite

/** The object store against a real S3 server.
  *
  * Every test here is about something only a server can answer. Bytes surviving a round
  * trip is the least of it: the interesting ones are a presigned PUT performed by a client
  * that knows nothing about the SDK, a 404 arriving without a body to deserialize, a
  * listing that spans continuation tokens, and a bulk delete. See [[TestGarage]] for why
  * this is a real server and not a mock.
  */
object S3ObjectStoreSuite extends IOSuite {

  override type Res = Stored

  /** Deliberately tiny pages, so that every listing in this suite spans several of them
    * and every bulk delete spans several batches. With S3's real limits — a thousand keys
    * each — the paging code would never run here, and prefix deletion is exactly where a
    * silent partial failure leaves data behind forever.
    */
  override def sharedResource: Resource[IO, Stored] = {
    val config = TestGarage.bucket("object-store")
    for {
      _     <- Resource.eval(Buckets.provision(config))
      store <- S3ObjectStore.withBatching(config, listPageSize = 2, deleteBatchSize = 3)
    } yield Stored(config, store)
  }

  test("a blob round-trips, byte for byte") { stored =>
    // Not text: an occurrence blob is zstd output, so the bytes that matter are the ones a
    // store might be tempted to re-encode.
    val blob = ByteVector(0x00, 0x01, 0x7f, 0x80.toByte, 0xff.toByte) ++
      ByteVector.fill(1000)(0xab.toByte)
    val key = ObjectKeys.occurrenceBlob(1L, "src/main/java/com/example/Widget.java")
    for {
      uri   <- stored.store.put(key, blob)
      bytes <- stored.store.get(uri)
    } yield expect
      .same(ObjectUri(stored.config.bucket, key), uri)
      .and(expect.same(blob, bytes))
  }

  test("an object bigger than one read chunk streams back whole") { stored =>
    // A raw index is hundreds of megabytes and must never become a ByteVector (spec §4),
    // so the streaming path is the one that matters — and it is the one that silently
    // truncates if the chunking is wrong.
    val large = ByteVector.fill(300_000)(0x5a.toByte)
    val key   = ObjectKeys.rawUpload(RawUploadRetention.Expiring, UUID.randomUUID())
    for {
      uri      <- stored.store.put(key, large)
      streamed <- stored.store.read(uri).compile.to(ByteVector)
    } yield expect.same(large.size, streamed.size).and(expect.same(large, streamed))
  }

  test("reading an object that was never written says which one") { stored =>
    val uri = stored.store.uriOf("snapshots/404/occurrences/Nowhere.java.hzob")
    stored.store.get(uri).attempt.map {
      case Left(ObjectStoreException(ObjectStoreError.NotFound(named))) =>
        expect.same(uri.render, named)
      case other => failure(s"expected NotFound, got $other")
    }
  }

  test("stat is the existence check, and reports the size") { stored =>
    val blob = ByteVector.fill(4_096)(0x11.toByte)
    val key  = ObjectKeys.occurrenceBlob(2L, "src/A.java")
    for {
      _       <- stored.store.put(key, blob)
      present <- stored.store.stat(key)
      absent  <- stored.store.stat("snapshots/2/occurrences/Absent.java.hzob")
    } yield expect
      .same(Some(4_096L), present.map(_.sizeBytes))
      .and(expect(present.exists(_.eTag.nonEmpty)))
      .and(expect.same(None, absent))
  }

  test("a re-upload replaces what was there (spec §4 idempotence)") { stored =>
    // Ingest is idempotent on (repo, commit_sha, tool_name), so a CI retry writes the same
    // keys again. If a store appended or refused, a retried job would corrupt a snapshot.
    val key = ObjectKeys.occurrenceBlob(3L, "src/Retried.java")
    for {
      _     <- stored.store.put(key, ByteVector.fill(10)(1))
      uri   <- stored.store.put(key, ByteVector.fill(20)(2))
      bytes <- stored.store.get(uri)
      stat  <- stored.store.stat(key)
    } yield expect
      .same(ByteVector.fill(20)(2), bytes)
      .and(expect.same(Some(20L), stat.map(_.sizeBytes)))
  }

  test("CI can upload with nothing but a URL and the bytes (spec §6)") { stored =>
    // The handshake the spec describes: GraphQL hands out a presigned URL and the index
    // goes straight to object storage, so the client sends no credentials and no headers
    // of its own. This is the piece most likely to be wrong — the SDK's default checksum
    // behaviour adds a signed header that `curl --upload-file` would not send — and it
    // cannot be tested without a server that checks signatures.
    val key      = ObjectKeys.rawUpload(RawUploadRetention.Permanent, UUID.randomUUID())
    val contents = ByteVector.encodeUtf8("an index.scip, pretend").fold(throw _, identity)
    for {
      upload <- stored.store.presignPut(key, 10.minutes)
      status <- put(upload.url, contents)
      landed <- stored.store.get(stored.store.uriOf(key))
    } yield expect
      .same(200, status)
      .and(expect.same(contents, landed))
      // Only `host`: anything else here is a header the CLI would have to be taught to
      // send, and the point of the presigned URL is that it does not.
      .and(expect.same(List("host"), upload.requiredHeaders.keys.toList.map(_.toLowerCase)))
  }

  test("a prefix delete takes everything under it and nothing beside it") { stored =>
    // How retention drops a snapshot (spec §4, §7): blob keys are derived from the
    // snapshot id, so GC is a prefix delete and never a walk of the document rows.
    val doomed   = (1 to 7).map(index => ObjectKeys.occurrenceBlob(10L, s"src/File$index.java"))
    val survivor = ObjectKeys.occurrenceBlob(11L, "src/Keep.java")
    for {
      _       <- doomed.toList.traverse_(key => stored.store.put(key, ByteVector(1)))
      _       <- stored.store.put(survivor, ByteVector(2))
      deleted <- stored.store.deletePrefix(ObjectKeys.snapshotPrefix(10L))
      gone    <- doomed.toList.traverse(stored.store.stat)
      kept    <- stored.store.stat(survivor)
    } yield expect
      .same(7, deleted)
      .and(expect(gone.forall(_.isEmpty)))
      .and(expect(kept.isDefined))
  }

  test("deleting a prefix with nothing under it is not an error") { stored =>
    stored.store.deletePrefix(ObjectKeys.snapshotPrefix(999L)).map(expect.same(0, _))
  }

  test("deleting keys deletes exactly those, in batches, and a missing key is no error") { stored =>
    // deleteBatchSize = 3 in `withBatching` below: seven keys take three requests.
    val doomed   = (1 to 7).toList.map(n => ObjectKeys.sourceText(20L, f"$n%040x", UUID.randomUUID()))
    val survivor = ObjectKeys.sourceText(20L, "f" * 40, UUID.randomUUID())
    for {
      _       <- (survivor :: doomed).traverse_(key => stored.store.put(key, ByteVector(1)))
      deleted <-
        S3ObjectStore
          .withBatching(stored.config, listPageSize = 2, deleteBatchSize = 3)
          .use(_.delete(doomed :+ ObjectKeys.sourceText(20L, "0" * 40, UUID.randomUUID())))
      gone <- doomed.traverse(stored.store.stat)
      kept <- stored.store.stat(survivor)
    } yield expect(deleted >= 7)
      .and(expect(gone.forall(_.isEmpty)))
      .and(expect(kept.isDefined))
  }

  test("the lifecycle rule expires the prefix the keys actually use") { stored =>
    // The agreement that has no other way to fail loudly: a rule selects by prefix, and a
    // rule whose prefix no longer matches the keys does not error — it just never fires.
    Buckets.lifecycleRules(stored.config).map { rules =>
      expect
        .same(
          List(
            (
              Buckets.RawUploadRuleId,
              ObjectKeys.rawUploadPrefix(RawUploadRetention.Expiring),
              Some(30)
            )
          ),
          rules
        )
        .and(
          // And the other prefix is covered by nothing, which is what "indefinitely" means
          // for a release upload (spec §7).
          expect(
            !rules.exists((_, prefix, _) =>
              ObjectKeys
                .rawUpload(RawUploadRetention.Permanent, UUID.randomUUID())
                .startsWith(prefix)
            )
          )
        )
    }
  }

  test("provisioning an already-provisioned bucket is a no-op, not a failure") { stored =>
    // It runs on every boot, which is the only way it reliably runs at all.
    Buckets.provision(stored.config) *>
      Buckets.lifecycleRules(stored.config).map(rules => expect.same(1, rules.size))
  }

  test("provisioning keeps the bucket's other lifecycle rules, and updates its own") { _ =>
    // A put replaces the whole configuration, so an operator's own rule is one careless
    // put away from being deleted on every boot.
    val config       = TestGarage.bucket("object-store-rules")
    val operatorRule = LifecycleRule
      .builder()
      .id("operator-rule")
      .status(ExpirationStatus.ENABLED)
      .filter(LifecycleRuleFilter.builder().prefix("operator/").build())
      .expiration(LifecycleExpiration.builder().days(1).build())
      .build()
    val replaceWithOperatorRule = S3Clients.client(config).use { client =>
      IO.blocking {
        val _ = client.putBucketLifecycleConfiguration(
          PutBucketLifecycleConfigurationRequest
            .builder()
            .bucket(config.bucket)
            .lifecycleConfiguration(
              BucketLifecycleConfiguration.builder().rules(operatorRule).build()
            )
            .build()
        )
      }
    }
    for {
      _     <- Buckets.provision(config)
      _     <- replaceWithOperatorRule
      _     <- Buckets.provision(config.copy(rawUploadRetentionDays = 7))
      _     <- Buckets.provision(config.copy(rawUploadRetentionDays = 7))
      rules <- Buckets.lifecycleRules(config)
    } yield expect.same(
      Set(
        ("operator-rule", "operator/", Some(1)),
        (
          Buckets.RawUploadRuleId,
          ObjectKeys.rawUploadPrefix(RawUploadRetention.Expiring),
          Some(7)
        )
      ),
      rules.toSet
    ) and expect.same(2, rules.size)
  }

  test("a store that cannot be reached is unavailable, not missing") { stored =>
    // The distinction a caller acts on: a missing object fails the job, an unreachable
    // store requeues it. Port 1 is never listening.
    val unreachable = stored.config.copy(endpoint = Some(URI.create("http://127.0.0.1:1")))
    S3ObjectStore
      .instance(unreachable)
      .use(_.put("snapshots/0/occurrences/A.java.hzob", ByteVector(1)))
      .attempt
      .map {
        case Left(ObjectStoreException(ObjectStoreError.Unavailable(_))) => success
        case other                                                       => failure(s"expected Unavailable, got $other")
      }
  }

  test("get refuses an object larger than maxGetBytes without reading it whole") { stored =>
    val key = ObjectKeys.sourceText(99L, "a" * 40, UUID.randomUUID())
    for {
      uri <- stored.store.put(key, ByteVector.fill(200)(0x41.toByte))
      res <-
        S3ObjectStore
          .withBatching(stored.config, listPageSize = 2, deleteBatchSize = 3, maxGetBytes = 100)
          .use(_.get(uri).attempt)
    } yield res match {
      case Left(ObjectStoreException(ObjectStoreError.Unavailable(msg))) =>
        expect(msg.contains("100"))
      case other => failure(s"expected Unavailable for oversized get, got $other")
    }
  }

  test("streaming read on a missing object fails with NotFound") { stored =>
    val missing = stored.store.uriOf("uploads/expiring/does-not-exist/index.scip")
    stored.store
      .read(missing)
      .compile
      .drain
      .attempt
      .map {
        case Left(ObjectStoreException(ObjectStoreError.NotFound(uri))) =>
          expect.same(missing.render, uri)
        case other => failure(s"expected NotFound, got $other")
      }
  }

  /** A plain HTTP PUT, with no headers and no credentials — a stand-in for the `horizon
    * upload` CLI, and deliberately not the SDK: using the SDK here would test that the
    * SDK agrees with itself.
    */
  private def put(url: String, bytes: ByteVector): IO[Int] =
    IO.blocking {
      HttpClient
        .newHttpClient()
        .send(
          HttpRequest
            .newBuilder(URI.create(url))
            .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes.toArray))
            .build(),
          HttpResponse.BodyHandlers.discarding()
        )
        .statusCode
    }
}

/** This suite's bucket, and a store over it. */
final case class Stored(config: S3Config, store: ObjectStore[IO])
