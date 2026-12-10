package horizon.ingest

import cats.effect.IO
import fs2.Stream
import skunk.*
import skunk.implicits.*

import horizon.db.*
import horizon.objects.InMemoryObjectStore
import horizon.scip.index.{
  ExternalSymbols,
  Fixtures,
  ScipDocument,
  ScipIndex,
  ScipMetadata,
  ToolInfo
}

/** Boots a database, runs an ingest, and reads the result back.
  *
  * Reads go through Skunk, like the API will — these tests are the first thing to exercise
  * the whole stack the way production does: real indexer bytes in, real Postgres out.
  */
final class IngestHarness(val database: TestPostgres.Database, val objects: InMemoryObjectStore) {

  def ingest(
      request: SnapshotRequest,
      documents: Vector[ScipDocument],
      external: ExternalSymbols = ExternalSymbols.empty
  ): IO[IngestSummary] =
    Sessions
      .pooled(database.config)
      .use(sessions =>
        SnapshotIngest
          .instance(sessions, objects)
          .run(request, Stream.emits(documents), IO.pure(external))
      )

  def count(table: String): IO[Long] =
    // The table name is a literal from the test, never input: Skunk parameterizes values,
    // not identifiers, so a counting helper has to interpolate the name itself.
    query(sql"SELECT count(*) FROM #$table".query(skunk.codec.all.int8)).map(_.head)

  def query[A](statement: Query[Void, A]): IO[List[A]] =
    Sessions.single(database.config).use(_.execute(statement))

  def one[A](statement: Query[Void, A]): IO[A] =
    Sessions.single(database.config).use(_.unique(statement))
}

object IngestHarness {

  def create(
      name: String,
      collation: TestPostgres.Collation = TestPostgres.Collation.Bytes
  ): IO[IngestHarness] =
    InMemoryObjectStore.create.map(IngestHarness(TestPostgres.migrated(name, collation), _))

  /** The real aggregated index: 26 documents of scip-java's own snapshot cases, with the
    * leaf-repository shape spec §7 says is the common case — every symbol it defines
    * carries the `. .` sentinel, while its references to the JDK are fully qualified.
    */
  lazy val realIndex: ScipIndex = Fixtures.readAll("java-common.index.scip")

  def request(
      org: String = "acme",
      name: String = "common",
      kind: SnapshotKind = SnapshotKind.BranchHead,
      commitSha: String = "1" * 40,
      ref: String = "refs/heads/main",
      metadata: ScipMetadata = realIndex.metadata,
      visibility: Visibility = Visibility.Internal
  ): SnapshotRequest =
    SnapshotRequest(
      repo = RepoCoordinates(
        org = org,
        name = name,
        defaultBranch = "main",
        visibility = visibility
      ),
      commitSha = commitSha,
      ref = ref,
      kind = kind,
      metadata = metadata
    )

  def metadata(
      tool: String = "scip-java",
      version: String = "0.10.0",
      root: String = "file:///build/repo/"
  ): ScipMetadata =
    ScipMetadata(projectRoot = root, tool = ToolInfo(tool, version))
}

/** One ingest, shared by a suite through weaver's `sharedResource`. */
final case class Ingested(harness: IngestHarness, summary: IngestSummary)
