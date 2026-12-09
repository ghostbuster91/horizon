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
import horizon.scip.index.RejectedRange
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

  /** An upload's handshake: the row for the repository GHE just described, with
    * `repo.visibility` as GHE answered for this upload (ADR 0018). The one place that may
    * make a repository *more* visible (ADR 0021), and the one that decides which row a
    * GHE repository is ([[RepoIdentity.record]], ADR 0023).
    */
  def upsertRepo(repo: RepoCoordinates): IO[RepoId] =
    RepoIdentity.sql(session).record(repo)

  /** Ingest's own lookup ([[RepoIdentity.resolve]]). An existing row keeps its visibility:
    * the worker read `repo` from that row when it claimed the job, so writing it back
    * could only undo a change that landed in between, GHE's webhook hiding the repository
    * or a newer upload (ADR 0021).
    */
  def resolveRepo(repo: RepoCoordinates): IO[RepoId] =
    RepoIdentity.sql(session).resolve(repo)

  /** Creates the snapshot row, replacing any previous snapshot of the same commit.
    *
    * Idempotency on `(repo, commit_sha)` is spec §4 item 5 as ADR 0049 has it, and it
    * matters because CI retries. The delete is what makes a re-upload *replace*: everything
    * a snapshot owns cascades from it, so the old documents, definitions, postings and
    * package links go with it, and no partial merge of two indexes can result.
    *
    * The delete and the insert share one transaction, so the two never observably happen
    * apart. What this does *not* fix is the window after that transaction commits: the
    * replaced snapshot's `ready` row is gone the moment this returns, so a retry that then
    * fails to reach [[markReady]] leaves no `ready` row for this commit at all until a
    * later upload succeeds. Closing that gap needs `(repo_id, commit_sha)` to tolerate
    * more than one live row — a schema change this layer does not make. What it
    * does clean up is the superseded snapshot's object storage, which the delete's
    * `ON DELETE CASCADE` never touches: best-effort, because the database row is already
    * gone and is the source of truth for what is "ready" either way.
    *
    * Two snapshots are not an upload's to replace (ADR 0026). The key has no ref in it, so
    * without this any job GHE starts for a commit, on whatever ref, would replace what
    * another ref uploaded for it.
    *
    *   - One uploaded from a protected ref, unless this upload is from a protected ref
    *     too, or from a tag ([[SnapshotRequest.replacesProtected]]). A branch that points
    *     at the head of `main` does not replace what `main` uploaded.
    *   - For a pull request's upload, whose commit GHE does not vouch for: any snapshot
    *     but the pull request's own.
    *
    * Such a snapshot stands while it is ready *or still being written*: were an ingest in
    * flight fair game, deleting its row on each of its job's attempts would fail the job
    * for good and leave the replacement in its place. A `failed` or `superseded` one is no
    * longer anybody's answer and is replaced like any other.
    *
    * The delete skips that row and the insert then meets it on the unique key, so the
    * check and the write cannot be raced apart. The answer is [[SnapshotPlacement.Kept]],
    * not a failure: the commit is indexed.
    *
    * Winning means two different things where a release is involved (ADR 0050 decision 3),
    * so that a commit which is a branch's head and a tag's release stays both, whichever
    * job comes last:
    *
    *   - A branch's upload, where the commit's snapshot carries a release: it takes the
    *     head and leaves the contents ([[SnapshotPlacement.TookHead]]). The tag's index
    *     has to stand, because its version is the release's. While that release is still
    *     being written by a running job, the branch's upload waits for it
    *     ([[SnapshotPlacement.Waits]]): it neither deletes the row under the other job,
    *     nor calls a commit indexed that nobody can read yet.
    *   - A release's upload, where the commit's snapshot is a branch's and is somebody's
    *     answer: it replaces the contents and keeps that branch's head, with its own ref
    *     as the `release_ref`. Any other snapshot is replaced by a plain release.
    */
  def replaceSnapshot(repo: RepoId, request: SnapshotRequest): IO[SnapshotPlacement] = {
    val upload = (request.replacesProtected, request.fromPullRequest, request.ref)
    val commit = (repo, request.commitSha)
    session.transaction
      .use { _ =>
        takeHead(request, upload, commit).flatMap {
          case Some(settled) => IO.pure((Nil, settled))
          case None          =>
            for {
              replaced <- all(SnapshotWriterStatements.deleteSnapshot, (upload, commit))
              row       = SnapshotRowPlan.of(request, replaced.headOption)
              inserted <- session.option(SnapshotWriterStatements.insertSnapshot)(
                            (repo, request, row)
                          )
              placement <- inserted match {
                             case Some(id) =>
                               recordTools(id, request).as(SnapshotPlacement.Created(id, row.kind))
                             case None => standing(request, upload, commit)
                           }
            } yield (replaced.map(_.id), placement)
        }
      }
      .flatTap { (replaced, _) =>
        replaced.traverse_ { old =>
          objects.deletePrefix(ObjectKeys.snapshotPrefix(old.value)).void.handleError(_ => ())
        }
      }
      .map(_._2)
  }

  /** A branch's upload at a commit whose snapshot carries a release (ADR 0050).
    *
    * A `ready` one gets the upload's ref and protection and becomes, or stays, a branch
    * head with the tag as its `release_ref`, and the ref's previous head ends.
    *
    * One that a running job is still writing is waited for: the upload's job goes back to
    * the queue and asks again. Taking its head now would call the commit indexed before
    * anyone can read it, and leave the branch without a snapshot of it should that ingest
    * fail; replacing it would delete the row under the other job, which would then do the
    * same in return. One that no job is writing any more (its worker died, its job waits
    * to be retried) is nobody's answer, and is replaced like any abandoned ingest.
    *
    * Nothing for a pull request's upload, which replaces only its own, and nothing where
    * ADR 0026 would not let the upload replace.
    */
  private def takeHead(
      request: SnapshotRequest,
      upload: (Boolean, Boolean, String),
      commit: (RepoId, String)
  ): IO[Option[SnapshotPlacement]] =
    if request.kind != SnapshotKind.BranchHead || request.fromPullRequest then IO.none
    else
      session
        .option(SnapshotWriterStatements.takeHead)(
          (request.ref, request.fromProtectedRef, commit, upload)
        )
        .flatMap {
          case Some(id) =>
            run(SnapshotWriterStatements.endOtherHeads, id).as(Some(SnapshotPlacement.TookHead(id)))
          case None =>
            session
              .option(SnapshotWriterStatements.releaseBeingWritten)((commit, upload))
              .map(_.map(SnapshotPlacement.Waits(_)))
        }

  /** What made the index (ADR 0049), in the transaction that creates the snapshot. */
  private def recordTools(snapshot: SnapshotId, request: SnapshotRequest): IO[Unit] = {
    val tools = request.indexedBy
    run(
      SnapshotWriterStatements.insertTools,
      (snapshot, Arr.fromFoldable(tools.map(_.name)), Arr.fromFoldable(tools.map(_.version)))
    ).void
  }

  /** The row the insert met: the snapshot the delete left standing. If it is not one,
    * another ingest of the same commit inserted in between, which fails this one to be
    * retried, as the unique key always did.
    */
  private def standing(
      request: SnapshotRequest,
      upload: (Boolean, Boolean, String),
      commit: (RepoId, String)
  ): IO[SnapshotPlacement] =
    session
      .option(SnapshotWriterStatements.leftStanding)((commit, upload))
      .flatMap {
        case Some(id) => IO.pure(SnapshotPlacement.Kept(id))
        case None     =>
          IO.raiseError(
            IllegalStateException(
              s"commit ${request.commitSha} is being ingested by another job; retrying"
            )
          )
      }

  /** Interns symbols, filling in metadata for the ones this document defines.
    *
    * One statement does both jobs. A symbol first seen as a *reference* has no metadata at
    * all — Horizon does not ingest `external_symbols`, so a reference carries the string and
    * nothing else (notes §2) — and a later snapshot that defines it should fill the gap
    * without a second round trip. `COALESCE` in the conflict clause is what makes that
    * safe in the other direction too: re-ingesting a reference must not erase a display
    * name some other repository's index provided.
    *
    * A second statement then names the symbols that still have no display name, from
    * their own strings ([[SymbolRow.fallbackName]]). Most of them are another document's
    * of this snapshot and get their real name when it is ingested. The rest are symbols of
    * code Horizon has not indexed (the JDK's, a third-party library's), and this name is
    * the only thing `searchSymbols` can find them by. It is a separate statement because
    * the upsert cannot tell a name the indexer gave from one read off the string, and the
    * second must never replace the first.
    */
  def internSymbols(rows: Vector[SymbolRow]): IO[Map[Digest128, SymbolId]] =
    if rows.isEmpty then IO.pure(Map.empty)
    else {
      // Sorted so that concurrent workers upserting an overlapping set of symbols (hot
      // JDK ones especially, e.g. `java/lang/Object#`) always acquire row locks in the
      // same order — unsorted `Map` iteration order here is exactly what turns two
      // workers' overlapping batches into a deadlock instead of one waiting on the other.
      val distinct = rows.distinctBy(_.hash).sortBy(row => (row.hash.hi, row.hash.lo))
      // Newly inserted rows were locked by the upsert just before, in the same transaction;
      // pre-existing rows whose `display_name` is still null were skipped by the upsert's
      // WHERE clause and are named here in hash order.
      val unnamed = distinct.flatMap { row =>
        if row.displayName.isEmpty then row.fallbackName.map(row.hash -> _) else None
      }
      batched(distinct)(chunk => run(SnapshotWriterStatements.insertSymbols(chunk.size), chunk)) *>
        batched(unnamed)(chunk =>
          run(SnapshotWriterStatements.nameUnnamedSymbols(chunk.size), chunk)
        ) *>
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
      source: Option[SourceTextClaim],
      tracked: Option[Boolean]
  ): IO[DocumentId] =
    one(
      SnapshotWriterStatements.insertDocument,
      DocumentRow(snapshot, path, language, facts, blobUri, source, tracked)
    )

  /** The `source_text` row for `repo`'s text with this git blob id (ADR 0033), created if
    * there is none, and in either case claimed: its `last_used_at` is now, which keeps
    * `SnapshotGc` off it for its grace period, long enough for the document naming it to be
    * written. `uri` is where a new row's object goes; an existing row keeps its own.
    *
    * Committed on its own, outside the document's transaction, so that the claim is
    * visible to `SnapshotGc` before the object is written.
    */
  def claimSourceText(repo: RepoId, gitBlobSha: String, uri: String): IO[SourceTextClaim] =
    one(SnapshotWriterStatements.claimSourceText, (repo, gitBlobSha, uri))

  /** The claimed row's object is written: the next claim of it writes nothing. */
  def markSourceTextStored(id: SourceTextId): IO[Unit] =
    run(SnapshotWriterStatements.markSourceTextStored, id).void

  /** Indexes a `source_text` row's contents in `source_text_search` for cross-repo text
    * search (ADR 0039). Idempotent under concurrent ingest of the same content.
    */
  def indexSourceText(id: SourceTextId, content: String): IO[Unit] =
    run(SnapshotWriterStatements.insertSourceTextSearch, (id, content)).void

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

  /** The build's resolved dependencies (ADR 0036), as `snapshot_dependency` rows.
    *
    * Two set-based statements over the whole list rather than a row at a time: a build
    * resolves thousands of packages, where its code references tens. The second runs
    * after the first has committed its rows, under read committed, so it also sees a
    * package another ingest inserted while the first waited on it. Sorted, so that two
    * ingests inserting overlapping lists take the unique index's locks in one order.
    */
  def recordDependencies(
      snapshot: SnapshotId,
      dependencies: Vector[ResolvedDependency]
  ): IO[Unit] = {
    val sorted  = ResolvedDependency.merge(dependencies)
    val names   = Arr.fromFoldable(sorted.map(_.name))
    val version = Arr.fromFoldable(sorted.map(_.version))
    val scopes  = Arr.fromFoldable(sorted.map(ResolvedDependency.scopeColumn))
    IO.whenA(sorted.nonEmpty)(
      run(SnapshotWriterStatements.insertPackages, (names, version)) *>
        run(SnapshotWriterStatements.insertDependencies, (snapshot, names, version, scopes)).void
    )
  }

  /** The snapshot's package aliases (ADR 0051): the ones its upload stated, and the ones
    * its documents showed, which only add to them. A pair is stored once, smaller name
    * first, and one that is both stated and inferred is recorded as stated.
    */
  def recordAliases(
      snapshot: SnapshotId,
      stated: Vector[(String, String)],
      inferred: Set[(String, String)]
  ): IO[Unit] = {
    val named                                                                = stated.distinct.sorted
    val shown                                                                = (inferred -- named).toVector.sorted
    def insert(pairs: Vector[(String, String)], inferred: Boolean): IO[Unit] =
      IO.whenA(pairs.nonEmpty)(
        run(
          SnapshotWriterStatements.insertAliases,
          (snapshot, inferred, Arr.fromFoldable(pairs.map(_._1)), Arr.fromFoldable(pairs.map(_._2)))
        ).void
      )
    insert(named, inferred = false) *> insert(shown, inferred = true)
  }

  /** The copies an upload stated (ADR 0051 decision 8), kept for the repository: a later
    * statement for the same package, version and carried package replaces the earlier one.
    * The caller has decided that this upload may state them
    * ([[SnapshotRequest.statesCopies]]).
    */
  def recordCopies(repo: RepoId, copies: Vector[PackageAlias]): IO[Unit] = {
    val stated = copies
      .flatMap(copy => copy.versions.map((a, b) => (copy.name, a, copy.alias, b)))
      // One row per conflict target in a statement: the last statement of a file stands.
      .groupMapReduce(c => (c._1, c._2, c._3))(identity)((_, last) => last)
      .values
      .toVector
      .sorted
    IO.whenA(stated.nonEmpty)(
      run(
        SnapshotWriterStatements.upsertCopies,
        (
          repo,
          Arr.fromFoldable(stated.map(_._1)),
          Arr.fromFoldable(stated.map(_._2)),
          Arr.fromFoldable(stated.map(_._3)),
          Arr.fromFoldable(stated.map(_._4))
        )
      ).void
    )
  }

  def warn(snapshot: SnapshotId, kind: String, detail: String): IO[Unit] =
    run(SnapshotWriterStatements.insertWarning, (snapshot, kind, detail)).void

  /** Every range the reader dropped from one document, kept as it was on the wire
    * (ADR 0031). Its `malformed_range` warning is the summary; these are the data.
    */
  def insertRejectedRanges(
      snapshot: SnapshotId,
      document: DocumentId,
      rejected: Vector[RejectedRange]
  ): IO[Int] =
    batched(rejected.map((snapshot, document, _))) { chunk =>
      run(SnapshotWriterStatements.insertRejectedRanges(chunk.size), chunk)
    }.as(rejected.size)

  /** The visibility flip of spec §4 item 3, plus the supersede of item 4.
    *
    * Both in one transaction, and both tiny: every read filters on `status`, so this single
    * commit is the moment a snapshot exists as far as the API is concerned. Ending the
    * previous head in the same breath is what stops two snapshots of one ref being `ready`
    * at once — a state no read is written to expect.
    *
    * The ref is read off the row, not taken from the upload: a tag's upload may have kept
    * a branch's head (ADR 0050). In order:
    *
    *   1. A snapshot that kept a branch's head for its release gives the head up if a
    *      newer one became `ready` on that branch while this was being written. It was
    *      written from the tag's job, which may finish long after the branch moved on,
    *      and must not take the branch back to this commit.
    *   2. The previous head of its ref ends ([[HeadEnding]]).
    *   3. Whatever else was its tag's release stops being it ([[ReleaseTags]]).
    */
  def markReady(snapshot: SnapshotId, sentinelRatio: Double): IO[Unit] =
    session.transaction.use { _ =>
      run(SnapshotWriterStatements.yieldToNewerHead, snapshot) *>
        run(SnapshotWriterStatements.endOtherHeads, snapshot) *>
        run(ReleaseTags.unmarkOthers, snapshot) *>
        run(ReleaseTags.supersedeOthers, snapshot) *>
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
    /** `SymbolKeys.nameKey`: what the symbol is called inside its package (ADR 0051). */
    nameKey: Digest128,
    text: String,
    packageName: String,
    packageVersion: String,
    descriptors: String,
    isSentinel: Boolean,
    displayName: Option[String],
    kindNum: Option[Int],
    /** The name read off the symbol string, for a symbol this document has no metadata
      * for. It only ever fills a `display_name` that is still null.
      */
    fallbackName: Option[String] = None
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

/** The commit's snapshot as an upload found and removed it. `live` is whether it was
  * somebody's answer, now or once its ingest finished.
  */
final case class ReplacedSnapshot(
    id: SnapshotId,
    ref: String,
    kind: SnapshotKind,
    fromProtectedRef: Boolean,
    live: Boolean
)

/** The row an upload's snapshot is written as: its `ref`, `kind`, protection and the tag
  * it is also the release of.
  */
final case class SnapshotRowPlan(
    ref: String,
    kind: SnapshotKind,
    fromProtectedRef: Boolean,
    releaseRef: Option[String]
)

object SnapshotRowPlan {

  /** As the upload says, with one exception (ADR 0050 decision 3): a release's upload at
    * a commit whose snapshot was a branch's, and somebody's answer, keeps that branch's
    * head. The row keeps the branch's ref and protection, and the upload's ref is its
    * `release_ref`. A pull request's snapshot, a `failed` or `superseded` one and a
    * release are replaced by a plain release.
    */
  def of(request: SnapshotRequest, replaced: Option[ReplacedSnapshot]): SnapshotRowPlan =
    replaced match {
      case Some(old)
          if request.kind == SnapshotKind.Release && old.live &&
            old.kind == SnapshotKind.BranchHead && !old.ref.startsWith("refs/pull/") =>
        SnapshotRowPlan(old.ref, SnapshotKind.BranchHead, old.fromProtectedRef, Some(request.ref))
      case _ =>
        SnapshotRowPlan(request.ref, request.kind, request.fromProtectedRef, None)
    }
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
    source: Option[SourceTextClaim],
    /** Whether git tracks the file at the commit (ADR 0046); `None` when not known. */
    tracked: Option[Boolean]
)

/** A `source_text` row as [[SnapshotWriter.claimSourceText]] left it: `stored` says whether
  * its object is already written, `searchIndexed` whether it already has a
  * `source_text_search` row (ADR 0039).
  */
final case class SourceTextClaim(
    id: SourceTextId,
    uri: String,
    stored: Boolean,
    searchIndexed: Boolean
)

private object SnapshotWriterStatements {

  private val commitKey: Fragment[(RepoId, String)] =
    sql"s.repo_id = ${Codecs.repoId} AND s.commit_sha = $text"

  /** Whether snapshot `s` stands against an upload (ADR 0026): it is somebody's answer, now
    * or once its ingest finishes, and either it is from a protected ref and the upload may
    * not replace those, or the upload is a pull request's and `s` is another ref's.
    *
    * The upload is `(replaces protected, from a pull request, its ref)`.
    */
  private val standsAgainst: Fragment[(Boolean, Boolean, String)] =
    sql"""(s.status IN ('pending', 'ingesting', 'ready')
           AND ((s.from_protected_ref AND NOT $bool) OR ($bool AND s.ref <> $text)))"""

  private val replacedDecoder: Decoder[ReplacedSnapshot] =
    (Codecs.snapshotId *: text *: Codecs.snapshotKind *: bool *: bool).to[ReplacedSnapshot]

  /** Returns the row(s) it removed — one at most, since `(repo_id, commit_sha)` is unique —
    * so the caller can clean up that snapshot's object storage afterwards, and see what the
    * commit's snapshot was. A snapshot that [[standsAgainst]] the upload is left where it
    * is.
    */
  val deleteSnapshot: Query[((Boolean, Boolean, String), (RepoId, String)), ReplacedSnapshot] =
    sql"""DELETE FROM snapshot s
           WHERE NOT $standsAgainst AND $commitKey
         RETURNING s.id, s.ref, s.kind, s.from_protected_ref,
                   s.status IN ('pending', 'ingesting', 'ready')""".query(replacedDecoder)

  val leftStanding: Query[((RepoId, String), (Boolean, Boolean, String)), SnapshotId] =
    sql"""SELECT s.id FROM snapshot s
           WHERE $commitKey AND $standsAgainst""".query(Codecs.snapshotId)

  /** [[SnapshotWriter.takeHead]]: the upload's ref, its protection, the commit, and the
    * upload as [[standsAgainst]] takes it. Only a `ready` snapshot's head is taken.
    */
  val takeHead: Query[
    (String, Boolean, (RepoId, String), (Boolean, Boolean, String)),
    SnapshotId
  ] =
    sql"""UPDATE snapshot s
             SET release_ref = CASE WHEN s.kind = 'release' THEN s.ref ELSE s.release_ref END,
                 kind = 'branch_head',
                 ref = $text,
                 from_protected_ref = $bool,
                 kept_until = NULL
           WHERE $commitKey
             AND s.status = 'ready'
             AND (s.kind = 'release' OR s.release_ref IS NOT NULL)
             AND NOT $standsAgainst
          RETURNING s.id""".query(Codecs.snapshotId)

  /** The commit's snapshot, if it carries a release that a running job is still writing.
    * Such a row is always a release's upload's, so the job is one whose upload is a
    * release of this commit; the asking upload is a branch's, and never that job's own.
    */
  val releaseBeingWritten: Query[((RepoId, String), (Boolean, Boolean, String)), SnapshotId] =
    sql"""SELECT s.id FROM snapshot s
           WHERE $commitKey
             AND s.status IN ('pending', 'ingesting')
             AND (s.kind = 'release' OR s.release_ref IS NOT NULL)
             AND NOT $standsAgainst
             AND EXISTS (
                   SELECT 1
                     FROM ingest_job j
                     JOIN index_upload u ON u.id = j.upload_id
                    WHERE j.status = 'running'
                      AND u.repo_id = s.repo_id
                      AND u.commit_sha = s.commit_sha
                      AND u.kind = 'release'
                 )""".query(Codecs.snapshotId)

  /** Every other `ready` snapshot on the ref of snapshot `me` stops being its head. */
  val endOtherHeads: Command[SnapshotId] =
    sql"""UPDATE snapshot s
             SET #${HeadEnding.set("s")}
            FROM snapshot me
           WHERE me.id = ${Codecs.snapshotId}
             AND s.repo_id = me.repo_id
             AND s.ref = me.ref
             AND s.status = 'ready'
             AND s.id <> me.id""".command

  /** A snapshot written with a branch's head kept for its release, when a head became
    * `ready` on that branch after this row was created: it is the release alone.
    */
  val yieldToNewerHead: Command[SnapshotId] =
    sql"""UPDATE snapshot me
             SET kind = 'release', ref = me.release_ref, release_ref = NULL
           WHERE me.id = ${Codecs.snapshotId}
             AND me.release_ref IS NOT NULL
             AND EXISTS (
                   SELECT 1 FROM snapshot newer
                    WHERE newer.repo_id = me.repo_id
                      AND newer.ref = me.ref
                      AND newer.status = 'ready'
                      AND newer.id <> me.id
                      AND newer.indexed_at > me.created_at
                 )""".command

  private val snapshotEncoder: Encoder[(RepoId, SnapshotRequest, SnapshotRowPlan)] =
    (Codecs.repoId *: text *: text *: Codecs.snapshotKind *: text.opt *: text *:
      Codecs.snapshotStatus *: bool *: bool)
      .contramap { (repo, request, row) =>
        (
          repo,
          request.commitSha,
          row.ref,
          row.kind,
          row.releaseRef,
          request.metadata.projectRoot,
          // Not `pending`: the row exists because a worker is writing to it right now.
          SnapshotStatus.Ingesting,
          row.fromProtectedRef,
          request.dependencies.isDefined
        )
      }

  /** No row when the commit still has one: [[deleteSnapshot]] left it standing, or another
    * ingest of the same commit inserted first.
    */
  val insertSnapshot: Query[(RepoId, SnapshotRequest, SnapshotRowPlan), SnapshotId] =
    sql"""INSERT INTO snapshot
            (repo_id, commit_sha, ref, kind, release_ref, project_root, status,
             from_protected_ref, has_dependency_list)
          VALUES ($snapshotEncoder)
          ON CONFLICT (repo_id, commit_sha) DO NOTHING
          RETURNING id""".query(Codecs.snapshotId)

  /** Two parallel arrays, unnested: a snapshot has as many tools as its job had indexes. */
  val insertTools: Command[(SnapshotId, Arr[String], Arr[String])] =
    sql"""INSERT INTO snapshot_tool (snapshot_id, name, version)
          SELECT ${Codecs.snapshotId}, name, version
            FROM unnest(${_text}, ${_text}) AS t(name, version)
          ON CONFLICT DO NOTHING""".command

  private val symbolEncoder: Encoder[SymbolRow] =
    (Codecs.digest128 *: Codecs.digest128 *: Codecs.digest128 *: text *: text *: text *: text *: bool *: text.opt *: int4.opt)
      .contramap { row =>
        (
          row.hash,
          row.key,
          row.nameKey,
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
            (symbol_hash, symbol_key, name_key, symbol_text, pkg_name, pkg_version, descriptors,
             is_sentinel_package, display_name, kind_num)
          VALUES ${symbolEncoder.values.list(size)}
          ON CONFLICT (symbol_hash) DO UPDATE
            SET display_name = COALESCE(EXCLUDED.display_name, symbol.display_name),
                kind_num = COALESCE(EXCLUDED.kind_num, symbol.kind_num)
          WHERE symbol.display_name IS DISTINCT FROM COALESCE(EXCLUDED.display_name, symbol.display_name)
             OR symbol.kind_num IS DISTINCT FROM COALESCE(EXCLUDED.kind_num, symbol.kind_num)""".command

  private val symbolNameEncoder: Encoder[(Digest128, String)] = Codecs.digest128 *: text

  def nameUnnamedSymbols(size: Int): Command[List[(Digest128, String)]] =
    sql"""UPDATE symbol
             SET display_name = named.display_name
            FROM (VALUES ${symbolNameEncoder.values.list(size)})
                 AS named(symbol_hash, display_name)
           WHERE symbol.symbol_hash = named.symbol_hash
             AND symbol.display_name IS NULL""".command

  def selectSymbolIds(size: Int): Query[List[Digest128], (Digest128, SymbolId)] =
    sql"""SELECT symbol_hash, id FROM symbol
           WHERE symbol_hash IN (${Codecs.digest128.list(size)})"""
      .query(Codecs.digest128 *: Codecs.symbolId)

  private val documentEncoder: Encoder[DocumentRow] =
    (Codecs.snapshotId *: text *: text.opt *: text.opt *: int4.opt *: text.opt *: text.opt *:
      Codecs.sourceTextId.opt *: bool.opt)
      .contramap { row =>
        (
          row.snapshot,
          row.path,
          row.language,
          row.facts.map(_.gitBlobSha),
          row.facts.map(_.lineCount),
          row.blobUri,
          row.source.map(_.uri),
          row.source.map(_.id),
          row.tracked
        )
      }

  val insertDocument: Query[DocumentRow, DocumentId] =
    sql"""INSERT INTO document
            (snapshot_id, relative_path, language, git_blob_sha, line_count,
             occurrence_blob_uri, source_uri, source_text_id, tracked)
          VALUES ($documentEncoder)
          RETURNING id""".query(Codecs.documentId)

  val claimSourceText: Query[(RepoId, String, String), SourceTextClaim] =
    sql"""INSERT INTO source_text (repo_id, git_blob_sha, uri)
          VALUES (${Codecs.repoId}, $text, $text)
          ON CONFLICT (repo_id, git_blob_sha) DO UPDATE SET last_used_at = now()
          RETURNING id, uri, stored,
                    EXISTS (SELECT 1 FROM source_text_search s WHERE s.source_text_id = source_text.id)"""
      .query(Codecs.sourceTextId *: text *: bool *: bool)
      .to[SourceTextClaim]

  val markSourceTextStored: Command[SourceTextId] =
    sql"""UPDATE source_text SET stored = true WHERE id = ${Codecs.sourceTextId}""".command

  val insertSourceTextSearch: Command[(SourceTextId, String)] =
    sql"""INSERT INTO source_text_search (source_text_id, content)
          VALUES (${Codecs.sourceTextId}, $text)
          ON CONFLICT (source_text_id) DO NOTHING""".command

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

  val insertPackages: Command[(Arr[String], Arr[String])] =
    sql"""INSERT INTO package (name, version)
          SELECT name, version FROM unnest(${_text}, ${_text}) AS d(name, version)
          ON CONFLICT (name, version) DO NOTHING""".command

  /** `scope` arrives as text, `''` for none: Skunk's arrays carry no nulls. */
  val insertDependencies: Command[(SnapshotId, Arr[String], Arr[String], Arr[String])] =
    sql"""INSERT INTO snapshot_dependency (snapshot_id, package_id, scope)
          SELECT ${Codecs.snapshotId}, p.id, NULLIF(d.scope, '')
            FROM unnest(${_text}, ${_text}, ${_text}) AS d(name, version, scope)
            JOIN package p ON p.name = d.name AND p.version = d.version
          ON CONFLICT DO NOTHING""".command

  val insertAliases: Command[(SnapshotId, Boolean, Arr[String], Arr[String])] =
    sql"""INSERT INTO snapshot_package_alias (snapshot_id, name_a, name_b, inferred)
          SELECT ${Codecs.snapshotId}, a.name_a, a.name_b, $bool
            FROM unnest(${_text}, ${_text}) AS a(name_a, name_b)
          ON CONFLICT DO NOTHING""".command

  val upsertCopies: Command[(RepoId, Arr[String], Arr[String], Arr[String], Arr[String])] =
    sql"""INSERT INTO package_copy (repo_id, name_a, version_a, name_b, version_b)
          SELECT ${Codecs.repoId}, c.name_a, c.version_a, c.name_b, c.version_b
            FROM unnest(${_text}, ${_text}, ${_text}, ${_text})
                 AS c(name_a, version_a, name_b, version_b)
          ON CONFLICT (repo_id, name_a, version_a, name_b) DO UPDATE
            SET version_b = EXCLUDED.version_b, stated_at = now()""".command

  val insertWarning: Command[(SnapshotId, String, String)] =
    sql"""INSERT INTO snapshot_warning (snapshot_id, kind, detail)
          VALUES (${Codecs.snapshotId}, $text, $text)""".command

  private val rejectedRangeEncoder: Encoder[(SnapshotId, DocumentId, RejectedRange)] =
    (Codecs.snapshotId *: Codecs.documentId *: int4 *: text *: bool *: int4 *: int4 *: int4 *:
      int4).contramap { case (snapshot, document, rejected) =>
      val r = rejected.range
      (
        snapshot,
        document,
        rejected.occurrenceIndex,
        rejected.symbol,
        rejected.enclosing,
        r.startLine,
        r.startCharacter,
        r.endLine,
        r.endCharacter
      )
    }

  /** `DO NOTHING` for the same reason as [[insertDefinitions]]: a re-run of the same
    * document is a retry.
    */
  def insertRejectedRanges(size: Int): Command[List[(SnapshotId, DocumentId, RejectedRange)]] =
    sql"""INSERT INTO rejected_range
            (snapshot_id, document_id, occurrence_index, symbol_text, enclosing,
             start_line, start_character, end_line, end_character)
          VALUES ${rejectedRangeEncoder.values.list(size)}
          ON CONFLICT DO NOTHING""".command

  val markReady: Command[(Double, SnapshotId)] =
    sql"""UPDATE snapshot SET status = 'ready', sentinel_ratio = $float8, indexed_at = now()
           WHERE id = ${Codecs.snapshotId}""".command

  val markFailed: Command[SnapshotId] =
    sql"UPDATE snapshot SET status = 'failed' WHERE id = ${Codecs.snapshotId}".command
}
