package horizon.ingest

import cats.effect.IO
import cats.syntax.all.*
import skunk.*
import skunk.codec.all.*
import skunk.data.Arr
import skunk.implicits.*

import horizon.db.*
import horizon.objects.{ObjectKeys, ObjectStore}
import horizon.occurrence.SourceFacts
import horizon.scip.{Digest128, RepoId}

/** Every statement ingest writes, and nothing else.
  *
  * Two things shape this file. The first is that **Skunk has no `COPY`**, so bulk loading
  * is multi-row `VALUES` built with `codec.values.list(n)`; chunking keeps that honest,
  * because Postgres caps a statement at 65535 bind parameters and an unbounded chunk would
  * turn a large document into a protocol error rather than a slow insert. The second is
  * that spec §4 forbids a long-running transaction: a document is written in its own
  * transaction and the snapshot becomes visible in a separate, tiny one, which is sound
  * only because every read filters `status = 'ready'`.
  *
  * Statements are values rather than inline SQL so that the parameter list and the decoder
  * sit next to each other, which is where a mismatch becomes obvious.
  */
/** The Skunk implementation is the only one there will be — tests run against a real
  * database, because the statements are the thing under test — so this is a class with a
  * private constructor rather than a trait with one implementation. [[SnapshotWriter.sql]]
  * is how you get one.
  */
final class SnapshotWriter private (session: Session[IO], objects: ObjectStore[IO]) {

  /** Rows per `VALUES` batch.
    *
    * 256 times the widest row here is comfortably inside Postgres's parameter cap, and
    * Skunk caches prepared statements by SQL text — so a fixed size means one cached
    * statement per shape, plus one for each remainder a document happens to produce.
    */
  private val BatchSize: Int = 256

  /** Runs `work` in a transaction on this writer's session.
    *
    * Exposed so the caller can decide what one transaction *is* — which for ingest means
    * one document (spec §4), a boundary this class has no business choosing on its behalf.
    */
  def transact[A](work: IO[A]): IO[A] =
    session.transaction.use(_ => work)

  /** An upload's handshake: resolves or creates the repository and records `repo.visibility`
    * as what GHE just answered for this upload (ADR 0018). The one place that may make a
    * repository *more* visible (ADR 0021).
    */
  def upsertRepo(repo: RepoCoordinates): IO[RepoId] =
    one(SnapshotWriterStatements.upsertRepo, repo)

  /** Ingest's own lookup: resolves the repository, creating it if a caller got here without
    * an upload. An existing row keeps its visibility. The worker read `repo` from that row
    * when it claimed the job, so writing it back could only undo a change that landed in
    * between: GHE's webhook hiding the repository, or a newer upload (ADR 0021).
    */
  def resolveRepo(repo: RepoCoordinates): IO[RepoId] =
    one(SnapshotWriterStatements.resolveRepo, repo)

  /** Creates the snapshot row, replacing any previous index of the same commit by the same
    * tool.
    *
    * Idempotency on `(repo, commit_sha, tool_name)` is spec §4 item 5, and it matters
    * because CI retries. The delete is what makes a re-upload *replace*: everything a
    * snapshot owns cascades from it, so the old documents, definitions, postings and
    * package links go with it, and no partial merge of two indexes can result.
    *
    * The delete and the insert share one transaction, so the two never observably happen
    * apart. What this does *not* fix is the window after that transaction commits: the
    * replaced snapshot's `ready` row is gone the moment this returns, so a retry that then
    * fails to reach [[markReady]] leaves no `ready` row for this commit at all until a
    * later upload succeeds. Closing that gap needs `(repo_id, commit_sha, tool_name)` to
    * tolerate more than one live row — a schema change this layer does not make. What it
    * does clean up is the superseded snapshot's object storage, which the delete's
    * `ON DELETE CASCADE` never touches: best-effort, because the database row is already
    * gone and is the source of truth for what is "ready" either way.
    */
  def replaceSnapshot(repo: RepoId, request: SnapshotRequest): IO[SnapshotId] =
    session.transaction
      .use { _ =>
        for {
          replaced <- all(
                        SnapshotWriterStatements.deleteSnapshot,
                        (repo, request.commitSha, request.metadata.tool.name)
                      )
          snapshot <- one(SnapshotWriterStatements.insertSnapshot, (repo, request))
        } yield (replaced, snapshot)
      }
      .flatTap { (replaced, _) =>
        replaced.traverse_ { old =>
          objects.deletePrefix(ObjectKeys.snapshotPrefix(old.value)).void.handleError(_ => ())
        }
      }
      .map(_._2)

  /** Interns symbols, filling in metadata for the ones this document defines.
    *
    * One statement does both jobs. A symbol first seen as a *reference* has no metadata at
    * all — Horizon does not ingest `external_symbols`, so a reference carries the string and
    * nothing else (notes §2) — and a later snapshot that defines it should fill the gap
    * without a second round trip. `COALESCE` in the conflict clause is what makes that
    * safe in the other direction too: re-ingesting a reference must not erase a display
    * name some other repository's index provided.
    */
  def internSymbols(rows: Vector[SymbolRow]): IO[Map[Digest128, SymbolId]] =
    if rows.isEmpty then IO.pure(Map.empty)
    else {
      // Sorted so that concurrent workers upserting an overlapping set of symbols (hot
      // JDK ones especially, e.g. `java/lang/Object#`) always acquire row locks in the
      // same order — unsorted `Map` iteration order here is exactly what turns two
      // workers' overlapping batches into a deadlock instead of one waiting on the other.
      val distinct = rows.distinctBy(_.hash).sortBy(row => (row.hash.hi, row.hash.lo))
      batched(distinct)(chunk => run(SnapshotWriterStatements.insertSymbols(chunk.size), chunk)) *>
        batched(distinct.map(_.hash))(chunk =>
          all(SnapshotWriterStatements.selectSymbolIds(chunk.size), chunk)
        )
          .map(_.flatten.toMap)
    }

  def insertDocument(
      snapshot: SnapshotId,
      path: String,
      language: Option[String],
      facts: Option[SourceFacts],
      blobUri: Option[String],
      sourceUri: Option[String]
  ): IO[DocumentId] =
    one(
      SnapshotWriterStatements.insertDocument,
      DocumentRow(snapshot, path, language, facts, blobUri, sourceUri)
    )

  def insertDefinitions(rows: Vector[DefinitionRow]): IO[Int] =
    batched(rows)(chunk => run(SnapshotWriterStatements.insertDefinitions(chunk.size), chunk))
      .as(rows.size)

  def insertPostings(rows: Vector[PostingRow]): IO[Int] =
    batched(rows)(chunk => run(SnapshotWriterStatements.insertPostings(chunk.size), chunk))
      .as(rows.size)

  /** Relationship flags are OR-ed on conflict, as the schema's comment promises: the same
    * pair can arrive twice in one snapshot from two documents, each knowing a different
    * half of the edge.
    */
  def insertRelationships(rows: Vector[RelationshipRow]): IO[Int] =
    batched(rows)(chunk => run(SnapshotWriterStatements.insertRelationships(chunk.size), chunk))
      .as(rows.size)

  /** Resolves package coordinates to ids, creating rows as needed.
    *
    * Row at a time on purpose: a snapshot provides one package and consumes tens, so this
    * is not the hot path, and `INSERT … ON CONFLICT DO UPDATE … RETURNING` is the only
    * shape that reliably returns an id whether or not the row already existed.
    */
  def upsertPackages(coordinates: Vector[(String, String)]): IO[Map[(String, String), PackageId]] =
    coordinates.distinct
      .traverse(coordinate =>
        one(SnapshotWriterStatements.upsertPackage, coordinate).map(coordinate -> _)
      )
      .map(_.toMap)

  def linkPackages(
      snapshot: SnapshotId,
      provided: Vector[PackageId],
      consumed: Vector[PackageId]
  ): IO[Unit] = {
    val writeProvided = batched(provided.distinct.map(_ -> snapshot)) { chunk =>
      run(SnapshotWriterStatements.insertProvided(chunk.size), chunk)
    }
    val writeConsumed = batched(consumed.distinct.map(_ -> snapshot)) { chunk =>
      run(SnapshotWriterStatements.insertConsumed(chunk.size), chunk)
    }
    (writeProvided *> writeConsumed).void
  }

  def warn(snapshot: SnapshotId, kind: String, detail: String): IO[Unit] =
    run(SnapshotWriterStatements.insertWarning, (snapshot, kind, detail)).void

  /** The visibility flip of spec §4 item 3, plus the supersede of item 4.
    *
    * Both in one transaction, and both tiny: every read filters on `status`, so this single
    * commit is the moment a snapshot exists as far as the API is concerned. Superseding the
    * previous head in the same breath is what stops two snapshots of one ref being `ready`
    * at once — a state no read is written to expect.
    */
  def markReady(
      snapshot: SnapshotId,
      repo: RepoId,
      ref: String,
      toolName: String,
      sentinelRatio: Double
  ): IO[Unit] =
    session.transaction.use { _ =>
      run(SnapshotWriterStatements.supersedePrevious, (repo, ref, toolName, snapshot)) *>
        run(SnapshotWriterStatements.markReady, (sentinelRatio, snapshot)).void
    }

  /** Leaves the snapshot's rows in place, invisible.
    *
    * Nothing reads a `failed` snapshot, and leaving the partial data is what lets a retry
    * replace it wholesale rather than merge into it. The reason goes to a warning row,
    * because `snapshot` deliberately has no error column — the job queue owns the
    * retryable error (spec §4), while a warning is what a *reader* of the snapshot should
    * see.
    */
  def markFailed(snapshot: SnapshotId, error: String): IO[Unit] =
    warn(snapshot, "ingest_failed", error) *>
      run(SnapshotWriterStatements.markFailed, snapshot).void

  /** Runs `use` over fixed-size chunks. See [[BatchSize]] for why the size is fixed. */
  private def batched[A, B](rows: Vector[A])(use: List[A] => IO[B]): IO[Vector[B]] =
    rows.grouped(BatchSize).toVector.traverse(chunk => use(chunk.toList))

  // Skunk's own `execute(statement, args)` overloads are deprecated in favour of the
  // curried form. These three wrap it once, so the call sites above read as "run this
  // command", "take the one row", "take all the rows" rather than repeating the shape.
  private def run[A](command: Command[A], args: A): IO[skunk.data.Completion] =
    session.execute(command)(args)

  private def one[A, B](query: Query[A, B], args: A): IO[B] =
    session.unique(query)(args)

  private def all[A, B](query: Query[A, B], args: A): IO[List[B]] =
    session.execute(query)(args)
}

/** The row shapes the statements take.
  *
  * Named types rather than tuples: a definition row has eleven numbers in it, and nothing
  * else in this system would catch two of them being swapped.
  */
final case class SymbolRow(
    hash: Digest128,
    key: Digest128,
    text: String,
    packageName: String,
    packageVersion: String,
    descriptors: String,
    isSentinel: Boolean,
    displayName: Option[String],
    kindNum: Option[Int]
)

final case class DefinitionRow(
    symbol: SymbolId,
    snapshot: SnapshotId,
    document: DocumentId,
    startLine: Int,
    startCharacter: Int,
    endLine: Int,
    endCharacter: Int,
    enclosing: Option[(Int, Int, Int, Int)],
    documentation: Vector[String],
    signature: Option[String]
)

final case class PostingRow(
    symbol: SymbolId,
    symbolKey: Digest128,
    document: DocumentId,
    snapshot: SnapshotId,
    repo: RepoId,
    refCount: Int,
    hasDefinition: Boolean
)

final case class RelationshipRow(
    snapshot: SnapshotId,
    from: SymbolId,
    to: SymbolId,
    flags: Int
)

object SnapshotWriter {

  /** `sql`, because that is all this layer is: the statements ingest writes. */
  def sql(session: Session[IO], objects: ObjectStore[IO]): SnapshotWriter =
    new SnapshotWriter(session, objects)
}

/** One `document` row. `facts` and `sourceUri` are null when the index carried no text
  * for the document (ADR 0014).
  */
final case class DocumentRow(
    snapshot: SnapshotId,
    path: String,
    language: Option[String],
    facts: Option[SourceFacts],
    blobUri: Option[String],
    sourceUri: Option[String]
)

private object SnapshotWriterStatements {

  private val repoEncoder: Encoder[RepoCoordinates] =
    (text *: text *: text *: Codecs.visibility).contramap { repo =>
      (repo.org, repo.name, repo.defaultBranch, repo.visibility)
    }

  /** `ON CONFLICT` names the expressions of `repo_ghe_identity`, the case-insensitive
    * unique index — so a repository renamed only in its casing updates rather than
    * duplicating (see the migration for why a duplicate repo row is a correctness bug).
    */
  val upsertRepo: Query[RepoCoordinates, RepoId] =
    sql"""INSERT INTO repo (ghe_org, ghe_name, default_branch, visibility)
          VALUES ($repoEncoder)
          ON CONFLICT (lower(ghe_org), lower(ghe_name)) DO UPDATE
            SET default_branch = EXCLUDED.default_branch,
                visibility = EXCLUDED.visibility
          RETURNING id""".query(Codecs.repoId)

  /** The `DO UPDATE` writes nothing new; it is there because `DO NOTHING` returns no row
    * for a repository that already exists.
    */
  val resolveRepo: Query[RepoCoordinates, RepoId] =
    sql"""INSERT INTO repo (ghe_org, ghe_name, default_branch, visibility)
          VALUES ($repoEncoder)
          ON CONFLICT (lower(ghe_org), lower(ghe_name)) DO UPDATE
            SET default_branch = repo.default_branch
          RETURNING id""".query(Codecs.repoId)

  /** Returns the id(s) it removed — one at most, since `(repo_id, commit_sha, tool_name)`
    * is unique — so the caller can clean up that snapshot's object storage afterwards.
    */
  val deleteSnapshot: Query[(RepoId, String, String), SnapshotId] =
    sql"""DELETE FROM snapshot
           WHERE repo_id = ${Codecs.repoId} AND commit_sha = $text AND tool_name = $text
         RETURNING id""".query(Codecs.snapshotId)

  private val snapshotEncoder: Encoder[(RepoId, SnapshotRequest)] =
    (Codecs.repoId *: text *: text *: Codecs.snapshotKind *: text *: text *: text *: Codecs.snapshotStatus)
      .contramap { (repo, request) =>
        (
          repo,
          request.commitSha,
          request.ref,
          request.kind,
          request.metadata.tool.name,
          request.metadata.tool.version,
          request.metadata.projectRoot,
          // Not `pending`: the row exists because a worker is writing to it right now.
          SnapshotStatus.Ingesting
        )
      }

  val insertSnapshot: Query[(RepoId, SnapshotRequest), SnapshotId] =
    sql"""INSERT INTO snapshot
            (repo_id, commit_sha, ref, kind, tool_name, tool_version, project_root, status)
          VALUES ($snapshotEncoder)
          RETURNING id""".query(Codecs.snapshotId)

  private val symbolEncoder: Encoder[SymbolRow] =
    (Codecs.digest128 *: Codecs.digest128 *: text *: text *: text *: text *: bool *: text.opt *: int4.opt)
      .contramap { row =>
        (
          row.hash,
          row.key,
          row.text,
          row.packageName,
          row.packageVersion,
          row.descriptors,
          row.isSentinel,
          row.displayName,
          row.kindNum
        )
      }

  def insertSymbols(size: Int): Command[List[SymbolRow]] =
    sql"""INSERT INTO symbol
            (symbol_hash, symbol_key, symbol_text, pkg_name, pkg_version, descriptors,
             is_sentinel_package, display_name, kind_num)
          VALUES ${symbolEncoder.values.list(size)}
          ON CONFLICT (symbol_hash) DO UPDATE
            SET display_name = COALESCE(EXCLUDED.display_name, symbol.display_name),
                kind_num = COALESCE(EXCLUDED.kind_num, symbol.kind_num)
          WHERE symbol.display_name IS DISTINCT FROM COALESCE(EXCLUDED.display_name, symbol.display_name)
             OR symbol.kind_num IS DISTINCT FROM COALESCE(EXCLUDED.kind_num, symbol.kind_num)""".command

  def selectSymbolIds(size: Int): Query[List[Digest128], (Digest128, SymbolId)] =
    sql"""SELECT symbol_hash, id FROM symbol
           WHERE symbol_hash IN (${Codecs.digest128.list(size)})"""
      .query(Codecs.digest128 *: Codecs.symbolId)

  private val documentEncoder: Encoder[DocumentRow] =
    (Codecs.snapshotId *: text *: text.opt *: text.opt *: int4.opt *: text.opt *: text.opt)
      .contramap { row =>
        (
          row.snapshot,
          row.path,
          row.language,
          row.facts.map(_.gitBlobSha),
          row.facts.map(_.lineCount),
          row.blobUri,
          row.sourceUri
        )
      }

  val insertDocument: Query[DocumentRow, DocumentId] =
    sql"""INSERT INTO document
            (snapshot_id, relative_path, language, git_blob_sha, line_count,
             occurrence_blob_uri, source_uri)
          VALUES ($documentEncoder)
          RETURNING id""".query(Codecs.documentId)

  private val definitionEncoder: Encoder[DefinitionRow] =
    (Codecs.symbolId *: Codecs.snapshotId *: Codecs.documentId *:
      int4 *: int4 *: int4 *: int4 *:
      int4.opt *: int4.opt *: int4.opt *: int4.opt *:
      _text *: text.opt).contramap { row =>
      (
        row.symbol,
        row.snapshot,
        row.document,
        row.startLine,
        row.startCharacter,
        row.endLine,
        row.endCharacter,
        row.enclosing.map(_._1),
        row.enclosing.map(_._2),
        row.enclosing.map(_._3),
        row.enclosing.map(_._4),
        Arr(row.documentation*),
        row.signature
      )
    }

  /** `DO NOTHING` because the key is `(snapshot, symbol, document)` and a re-run of the
    * same document is a retry, not new information.
    */
  def insertDefinitions(size: Int): Command[List[DefinitionRow]] =
    sql"""INSERT INTO definition
            (symbol_id, snapshot_id, document_id, sl, sc, el, ec,
             enclosing_sl, enclosing_sc, enclosing_el, enclosing_ec, documentation, signature_text)
          VALUES ${definitionEncoder.values.list(size)}
          ON CONFLICT DO NOTHING""".command

  private val postingEncoder: Encoder[PostingRow] =
    (Codecs.symbolId *: Codecs.digest128 *: Codecs.documentId *: Codecs.snapshotId *:
      Codecs.repoId *: int4 *: bool).contramap { row =>
      (
        row.symbol,
        row.symbolKey,
        row.document,
        row.snapshot,
        row.repo,
        row.refCount,
        row.hasDefinition
      )
    }

  def insertPostings(size: Int): Command[List[PostingRow]] =
    sql"""INSERT INTO symbol_document
            (symbol_id, symbol_key, document_id, snapshot_id, repo_id, ref_count, has_definition)
          VALUES ${postingEncoder.values.list(size)}
          ON CONFLICT DO NOTHING""".command

  private val relationshipEncoder: Encoder[RelationshipRow] =
    (Codecs.snapshotId *: Codecs.symbolId *: Codecs.symbolId *: int2).contramap { row =>
      (row.snapshot, row.from, row.to, row.flags.toShort)
    }

  def insertRelationships(size: Int): Command[List[RelationshipRow]] =
    sql"""INSERT INTO symbol_relationship (snapshot_id, from_symbol_id, to_symbol_id, flags)
          VALUES ${relationshipEncoder.values.list(size)}
          ON CONFLICT (snapshot_id, from_symbol_id, to_symbol_id) DO UPDATE
            SET flags = symbol_relationship.flags | EXCLUDED.flags""".command

  /** The `DO UPDATE SET name = EXCLUDED.name` is a no-op write whose purpose is to make
    * `RETURNING` produce a row for an existing package as well as a new one.
    */
  val upsertPackage: Query[(String, String), PackageId] =
    sql"""INSERT INTO package (name, version) VALUES ($text, $text)
          ON CONFLICT (name, version) DO UPDATE SET name = EXCLUDED.name
          RETURNING id""".query(Codecs.packageId)

  /** Bound to a named codec rather than composed inline: `a *: b` inside an interpolation
    * parses as a repeated type application and will not compile there.
    */
  private val packageLink: Codec[(PackageId, SnapshotId)] =
    Codecs.packageId *: Codecs.snapshotId

  def insertProvided(size: Int): Command[List[(PackageId, SnapshotId)]] =
    sql"""INSERT INTO package_provided_by (package_id, snapshot_id)
          VALUES ${packageLink.values.list(size)}
          ON CONFLICT DO NOTHING""".command

  def insertConsumed(size: Int): Command[List[(PackageId, SnapshotId)]] =
    sql"""INSERT INTO package_consumed_by (package_id, snapshot_id)
          VALUES ${packageLink.values.list(size)}
          ON CONFLICT DO NOTHING""".command

  val insertWarning: Command[(SnapshotId, String, String)] =
    sql"""INSERT INTO snapshot_warning (snapshot_id, kind, detail)
          VALUES (${Codecs.snapshotId}, $text, $text)""".command

  /** Scoped to `tool_name` as well as `ref`: two tools indexing the same branch each keep
    * their own `ready` head, so a second tool's snapshot must not supersede the first's.
    */
  val supersedePrevious: Command[(RepoId, String, String, SnapshotId)] =
    sql"""UPDATE snapshot SET status = 'superseded'
           WHERE repo_id = ${Codecs.repoId} AND ref = $text AND tool_name = $text
             AND status = 'ready' AND id <> ${Codecs.snapshotId}""".command

  val markReady: Command[(Double, SnapshotId)] =
    sql"""UPDATE snapshot SET status = 'ready', sentinel_ratio = $float8, indexed_at = now()
           WHERE id = ${Codecs.snapshotId}""".command

  val markFailed: Command[SnapshotId] =
    sql"UPDATE snapshot SET status = 'failed' WHERE id = ${Codecs.snapshotId}".command
}
