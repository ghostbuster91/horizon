# Plan: source text from `horizon upload` (ADR 0014)

Implementation plan for [ADR 0014](../adr/0014-source-text-from-upload.md). Each phase
leaves `sbt test` green and is independently committable. Phases 1–4 are additive (the
mirror keeps working throughout). Phase 5 is the removal, after one release.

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

## Phase 4: API reads text from object storage

- `DocumentHandle` carries `sourceUri`. `DocumentResolver.loadText`:
  - `Some(uri)` → `objects.get` → `SourceText.decode`;
  - `None` → the mirror (transition fallback, when configured) → otherwise `""`.
- Make sure the `Document` batch query selecting handles includes the column (no
  per-document query).
- Tests:
  - `Document.text` served from S3 with the mirror absent;
  - the fallback still serves old snapshots.
- Move the MCP end-to-end test (`4ad3f62`) and any LSP integration test onto filled
  indexes, so they no longer need `TestGitMirrors` for text.
- Real check: upload the zinc/sbt pair through the real CLI with
  `HORIZON_GIT_MIRROR_ROOT` unset (worker still needs it until Phase 5, so for now with
  a fresh empty root), open a file over GraphiQL, and confirm text and positions line
  up.

## Phase 5: Remove the mirror (after one release)

- `IngestWorker`: stop opening the mirror. Remove the `GitError` cases from
  `isPermanentFailure`.
- Delete:
  - `modules/git` (`GitMirrors`, `GitSnapshot`, `SymlinkTarget`, `GitError`);
  - its tests and the test doubles (`GitHasEverything`, `GitMissing`,
    `TestGitMirrors`);
  - the `git` module from `build.sbt`, and JGit from the server modules' dependencies
    (keep it for `api-client`);
  - `HORIZON_GIT_MIRROR_ROOT`, `HORIZON_GIT_TOKEN` and `HORIZON_GIT_USERNAME` from
    `ApiConfig`/`WorkerConfig`;
  - the mirror fallback in `loadText`.
- Migration: `repo.clone_url` nullable.
  - `repo register --clone-url` becomes optional.
  - `--clone-url` on `upload` is deprecated: accepted, ignored, with a warning.
- `Dockerfile`: drop `/var/lib/horizon/mirrors`, the `VOLUME` and the env var.
  Re-run `jdeps --print-module-deps` over `lib/*.jar`, since dropping JGit may shrink
  the jlink module list.
- Mark ADR 0003 `Superseded by 0014` and ADR 0014 `Accepted`. Update the ADR index.

## Phase 6: Docs

- `docs/spec.md`:
  - §3: storage, with no mirrors;
  - §4: ingest steps — remove "fetches the bare mirror; asserts the commit sha
    exists", and change the blob-sha mismatch paragraph;
  - §6: the upload flow, mentioning the fill;
  - §7: operations — remove the mirror volume.
- `README.md`: the CI snippet (no `--clone-url`), the env var list, and the
  `modules/git` row.
- `AGENTS.md`:
  - the module graph and the `git` entry;
  - "Ingest pipeline" step 4 (no mirror);
  - the test-doubles list.

## Decisions taken (see ADR 0014)

- Per-snapshot source objects, no deduplication across snapshots.
- Missing or refused files are warnings, in the CLI and in the snapshot. Never failures.
- One release of mirror fallback for old snapshots, no backfill command.
