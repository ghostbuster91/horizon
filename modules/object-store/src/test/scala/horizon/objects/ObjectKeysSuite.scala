package horizon.objects

import java.util.UUID

import weaver.SimpleIOSuite

/** The bucket layout, and the URIs that go into the database.
  *
  * Pure, and worth testing anyway: these strings are a contract between three things that
  * never meet — the lifecycle rule, retention's prefix delete, and the `document` rows that
  * name a blob. Each one fails silently when they disagree.
  */
object ObjectKeysSuite extends SimpleIOSuite {

  private val uploadId = UUID.fromString("0a3f1b4d-5c6e-4a7b-8c9d-0e1f2a3b4c5d")

  pureTest("the two retentions live under different prefixes") {
    // Not cosmetic: a lifecycle rule selects by prefix, so an expiring upload and a
    // permanent one *have* to be distinguishable by path or the rule cannot tell them
    // apart (spec §7).
    val expiring  = ObjectKeys.rawUpload(RawUploadRetention.Expiring, uploadId)
    val permanent = ObjectKeys.rawUpload(RawUploadRetention.Permanent, uploadId)
    expect.all(
      expiring == s"uploads/expiring/$uploadId/index.scip",
      permanent == s"uploads/permanent/$uploadId/index.scip",
      expiring.startsWith(ObjectKeys.rawUploadPrefix(RawUploadRetention.Expiring)),
      !permanent.startsWith(ObjectKeys.rawUploadPrefix(RawUploadRetention.Expiring))
    )
  }

  pureTest("a snapshot's blobs are all under its own prefix") {
    // What makes retention a single prefix delete instead of a walk of the document rows.
    val blob = ObjectKeys.occurrenceBlob(42L, "src/main/java/com/example/Widget.java")
    expect.all(
      blob == "snapshots/42/occurrences/src/main/java/com/example/Widget.java.hzob",
      blob.startsWith(ObjectKeys.snapshotPrefix(42L)),
      !blob.startsWith(ObjectKeys.snapshotPrefix(4L))
    )
  }

  pureTest("a URI round-trips through the text column") {
    val uri = ObjectUri("horizon-blobs", "snapshots/7/occurrences/src/A.java.hzob")
    expect.same(Right(uri), ObjectUri.parse(uri.render))
  }

  pureTest("anything else is a malformed URI, not a guess") {
    // A row that does not parse is corrupt, and inventing a bucket for it would surface as
    // a confusing NotFound somewhere else entirely.
    val rejected = List(
      "snapshots/7/a.hzob", // no scheme
      "s3://",              // no bucket, no key
      "s3://bucket",        // no key
      "s3://bucket/",       // empty key
      "s3:///key",          // empty bucket
      "file:///tmp/a.hzob"  // a different scheme
    )
    forEach(rejected)(value =>
      expect.same(Left(ObjectStoreError.MalformedUri(value)), ObjectUri.parse(value))
    )
  }

  pureTest("S3Config pathStyle defaults to true only when a custom endpoint is set") {
    val custom = Some(java.net.URI.create("http://localhost:3900"))
    expect.all(
      !S3Config.defaultPathStyle(endpoint = None, configured = None),
      S3Config.defaultPathStyle(endpoint = custom, configured = None),
      S3Config.defaultPathStyle(endpoint = None, configured = Some(true)),
      !S3Config.defaultPathStyle(endpoint = custom, configured = Some(false))
    )
  }
}
