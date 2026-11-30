# Plan: source text from `horizon upload` (ADR 0014)

Implementation plan for [ADR 0014](../adr/0014-source-text-from-upload.md), kept as the
record of how it was done. Each phase left `sbt test` green and was committed on its
own; phases 4–6 were done together, without a transition.

## Phase 0: Measure and correct the notes (done 2026-11-30)

Results are in `docs/scip-notes.md` §3 and §4:

- **Text in the real indexes.** zinc has 231 of 428 documents with text, sbt 1,309 of
  1,366. All of them are Scala 3 (TASTy), which always embeds it. The documents without
  text are Java and Scala 2.
- **Fill cost.** Filling in adds 627 KB to zinc's 16 MB index (+3.9%) and 175 KB to
  sbt's 55 MB (+0.3%). Per-snapshot sources zstd'd per file come to 0.67 MB and
  1.84 MB.
- **On disk.** Every document without text was present in the checkout.
- **§3 corrected.** The aggregator copies documents from the shard since scip-java
  `d782de54`, so it no longer strips fields. The front-ends just never write
  `syntax_kind`, `diagnostics` or `position_encoding`.

Still citing the old §3/§4 meaning ("mirrors are required", "the aggregator drops
fields"), to fix in the phase that touches each one:

- Phase 1: `ScipDocument.scala` (class doc and `text` doc), `ScipIndexError.scala:54`,
  `ScipIndexReaderSuite.scala:201`, `modules/scip-index/src/test/resources/README.md`.
- Phase 3: `StorageClaimsSuite.scala:57`.
- Phase 5: the ADR 0003 context (via its superseded status), and
  `GitSnapshot.scala` (deleted).
- Phase 6: `docs/spec.md:307` and `:456`, `README.md:299`, `AGENTS.md:107`.

## Phase 1: Index rewriting in `scip-index` (done 2026-11-30)

`ScipTextFill` and `ScipTextFillSuite`. On the real zinc and sbt indexes: nothing found
gives back identical bytes, and filling from the checkouts gives every document text
(428/428, 1,366/1,366) with all external symbols kept.

- Add a frame-level writer next to `ScipIndexReader`, e.g.
  `ScipIndexRewrite.fillText(in, out, lookup: String => IO[Option[String]])`:
  - Walk the top-level fields as the reader does (`Frames`).
  - Copy non-`documents` frames byte-for-byte. Metadata and `external_symbols` must
    survive untouched.
  - For `documents`: parse `wire.Document`. If `text` is empty, ask `lookup` for
    `relative_path`, `setText`, and re-serialize with the same tag.
  - It must work on both layouts: scip-java's concatenated stream (notes §1) and a
    single-message index, which is what upstream indexers write. Both are the same
    top-level field sequence.
- Report a summary: filled, already present, missing, refused (outside root).
- Tests (`StreamLayoutSuite` style, on the committed fixture). `java-common.index.scip`
  already carries text in all 26 documents, which gives a natural oracle: strip the
  text, fill it back with a lookup over the fixture's own texts, and the result must
  equal the original.
  - a round trip with a no-op lookup is byte-identical, frame by frame;
  - a filled index parses with `Index.parseFrom` and with the streaming reader, with
    text set;
  - pre-existing text is never overwritten.

## Phase 2: `horizon upload` fills text (done 2026-11-30)

`CheckoutSources` (the restricted lookup) and `IndexFill` (the temporary filled index),
used by `Main.runUpload`. Two additions to the original plan:

- When `project_root` does not exist on the uploading machine (the index was built in a
  container), paths resolve against the source root instead.
- A source root that does not exist fails the upload, because it is a misconfigured
  step rather than a missing file.

A real `horizon upload` of the zinc index filled 197 documents and kept 231, with none
missing or refused.

- In `UploadClient.upload`, before `Files.size`:
  - rewrite `indexPath` into a temporary file (fs2 `Files.tempFile`, a `Resource`);
  - declare and PUT that file's size.
- Resolve paths against `Metadata.project_root` (a `file://` URI on the CI machine).
  Confine to `--source-root` (default: the git top level of the cwd, falling back to the
  cwd):
  - canonicalize with `toRealPath`;
  - refuse anything not under the root.
- Print the summary to stderr. Missing or refused files are warnings and never fail the
  upload.
- Add a `--no-fill-text` escape hatch, for indexes that already embed text and huge
  repos where the copy is not wanted.
- `--clone-url` stays accepted (the server still uses it until Phase 5) but is no
  longer required by the docs.
- Tests:
  - path confinement: `..`, an absolute `relative_path`, a symlink leaving the root, a
    `project_root` outside the root;
  - a missing file;
  - non-UTF-8 bytes;
  - the uploaded size equals the rewritten file.

## Phase 3: Ingest stores text (done 2026-11-30)

Differences from the outline below:

- `SourceText` stores a plain zstd frame with no Horizon header. Text has no format to
  version, and the frame's own magic number and content size are enough to check before
  decompressing.
- The facts it derives are `SourceFacts`, in `occurrence-blob`, so the write path no
  longer needs `GitBlob`.
- `GcReport.blobsDeleted` now counts source objects too, because they are deleted by the
  same prefix delete.
- The worker's progress test now watches source writes instead of `git.blob` calls,
  which ingest no longer makes when a document has text.

- Migration `V6__document_source.sql`: `ALTER TABLE document ADD COLUMN source_uri
  text`, with a comment pointing at ADR 0014. Rewrite the `git_blob_sha` column comment
  to say it is computed from the uploaded text.
- `ObjectKeys.sourceText(snapshotId, relativePath)` →
  `snapshots/<id>/sources/<path>.zst`. It lives under `snapshotPrefix`, so
  `SnapshotGc` needs no change. Add an assertion in its suite that sources are deleted
  with the snapshot.
- Add a `SourceText` codec (zstd, UTF-8) next to `OccurrenceBlob` in
  `modules/occurrence-blob`.
- `SnapshotIngest.writeDocument`:
  - `storeSource` for **both** kinds, before the `document` row (the existing "object
    first, then the row naming it" order);
  - `line_count` and `git_blob_sha` from the text;
  - `missing_source_text` warning when the text is empty.
- While the mirror still exists, `git_blob_sha` comes from the text when present and
  from the mirror otherwise. `missing_git_blob` is only raised when both are absent.
- `SnapshotWriter.insertDocument` takes `sourceUri`.
- Tests: ingest the committed fixture, which already carries text, against Garage. For
  the missing-text path, strip the text with Phase 1's rewrite.
  - the object exists and decodes to the text;
  - the row has `source_uri`, `line_count` and the expected sha (check against
    `git hash-object` output for a known string);
  - a release snapshot gets sources and no occurrence blobs.

## Phases 4–6: API reads text from S3; mirror removed; docs (done 2026-11-30)

Done as one step, without the planned transition: older snapshots were not worth
carrying a second source of text for.

- **API.** `Document.text` reads `document.source_uri` through the object store, and
  is empty when there is none. The mirror is gone from `AppResources`, `ApiConfig`,
  `SnapshotRow` and `DocumentHandle`.
- **Worker.** It no longer opens a mirror. `SnapshotIngest.run` takes no `GitSnapshot`,
  and a document without text is a `missing_source_text` warning.
- **Removed.** `modules/git`, `HORIZON_GIT_MIRROR_ROOT`, `HORIZON_GIT_TOKEN`,
  `HORIZON_GIT_USERNAME`, the test doubles (`GitHasEverything`, `GitMissing`,
  `TestGitMirrors`, `ApiHarness.NoGit`, the fake mirrors in `CrossRepoFixture` and
  `NavigationApiSuite`), and the `Dockerfile` volume.
- **Unchanged.** The jlink module list, because `api-client` still ships JGit for the
  user's checkout.
- **Worker tests.** They now inject failures through `ObservingObjectStore`
  (`onPut`/`onRead`). The cancellation test blocks on the first write, not the read:
  a block inside the index reader's `IO.blocking` read cannot be cancelled.
- **Fixed on the way.** `IngestWorker.isPermanentFailure` and `IngestJobs`' error
  description now look through causes. fs2's `toInputStream` wraps a failing upload
  stream in `IOException("UpStream failed")`, so a missing upload was being retried as
  transient, and every read failure was recorded as just "UpStream failed".
- **`clone_url` dropped (V7).** It drove nothing else. Removed with it:
  `createIndexUpload`'s `repo.cloneUrl` input field, the `--clone-url` flags on
  `upload` and `repo register`, and `RepoCoordinates.cloneUrl`. Older CLIs are not
  supported.
- **Docs.** ADR 0014 is *Accepted* and ADR 0003 *Superseded by 0014*. `docs/spec.md`,
  `README.md` and `AGENTS.md` describe the upload-supplied text.

## Real check (done 2026-11-30)

Run on the staged `horizon` binary, with no mirror anywhere, against a throwaway
Postgres and Garage:

- **Startup.** `/healthz` and `/readyz` answered 200.
- **Uploads.** zinc v2.1.0 went in as a release and sbt @ 99470e1 as a branch head,
  through `horizon upload` from their checkouts, using the default source root. zinc
  filled 197 documents and kept 231 embedded ones. Both reached `READY` (428 and 1,366
  documents) with no warnings.
- **Stored text.** All 1,794 stored `git_blob_sha` values match `git hash-object` on
  the checkout's files.
- **Served text.** Read anonymously through the `McpFileText` persisted query, a Java
  file filled by the CLI and a Scala 3 file embedded by the indexer are byte-identical
  to disk.
- **Positions.** `McpSymbolAt` on an sbt reference to `xsbti.HashedVirtualFileRef`
  resolves EXACT into zinc v2.1.0, and the definition range in the served text is
  exactly `HashedVirtualFileRef`.

## Decisions taken (see ADR 0014)

- Per-snapshot source objects, no deduplication across snapshots.
- Missing or refused files are warnings, in the CLI and in the snapshot. Never failures.
- No mirror fallback and no backfill: snapshots from before the change show empty text
  until re-uploaded.
