# 0014: Source text is supplied by `horizon upload`, not by a git mirror

- **Status**: Accepted (items 2 and 4 amended by [0033](0033-every-tracked-file-stored-once-per-content.md): every tracked file is uploaded, and texts are stored once per repository and content)
- **Supersedes**: [0003](0003-bare-git-mirrors-via-jgit.md)

## Context

SCIP indexes carry no file contents unless the indexer was asked for them
(`docs/scip-notes.md` §4), so ADR 0003 made bare git mirrors a required, server-side
component: the worker clones/fetches every indexed repository from GHE, and the API reads
`Document.text` out of the mirror at the snapshot's commit.

That has three costs:

1. **State.** The mirror volume is the only stateful component outside Postgres and S3.
   It has to be sized and backed up. Its fetch lock is per process, so two workers
   cannot safely share a volume, which blocks scaling workers out.
2. **A second path into GHE.** The server needs its own git credentials
   (`HORIZON_GIT_TOKEN`) and network reach to every repository, separate from the CI
   that already has the checkout.
3. **Gaps.** A mirror only has committed files. Build-generated sources the compiler
   indexed (`src_managed`) are `missing_git_blob` warnings, and a dirty build tree yields
   text that does not match the index.

Getting the indexer to embed the text instead was considered and rejected. scip-java
only does it with `-Xplugin:scip -text:on`, which `scip-java index` never passes, so it
would need a fork change. More importantly, Horizon is meant to take other languages
through *upstream* indexers (scip-go, rust-analyzer's SCIP output) without forking
them. The source therefore cannot depend on an indexer option.

Uploading a separate source archive next to the index was also considered. It needs a
second presigned PUT, finalize-time checks and retention for a second object, and a
choice of what to put in it. `git archive HEAD` has the mirror's gap with generated
sources. A working-tree tarball risks shipping build outputs and stray secrets.

## Decision

**`horizon upload` fills in `Document.text` from the CI checkout before uploading.** The
server takes source text from the index and nowhere else.

1. **Client-side fill.** The CLI streams the index one top-level frame at a time,
   copying every frame byte-for-byte except `documents`. For each document whose `text`
   is empty, it reads `project_root` + `relative_path` from disk and sets `text`. A
   document that already has text (scip-java's Scala 3 path always embeds it) is left
   alone. The rewritten index goes to a temporary file, and that file is what gets
   uploaded. The upload protocol (`createIndexUpload` → PUT → `finalizeIndexUpload`) is
   unchanged.
2. **Only what the index names.** The upload contains exactly the files the indexer
   indexed: generated sources included (they are on disk after the build), nothing
   outside the index (no README, `.env` or build outputs).
3. **Confinement.** Every resolved path, after symlinks are followed, must lie under the
   source root (default: the git top level of the working directory, overridable with
   `--source-root`). A path outside it, or a missing file, is a CLI warning and the
   document is uploaded without text. It is never an error that fails CI.
4. **Storage.** Ingest writes each document's text as its own zstd object at
   `snapshots/<id>/sources/<relative_path>.zst`, recorded in a new
   `document.source_uri` column. This is done for **both** snapshot kinds: a `release`
   still has no occurrence blobs, but jumping into a release must show the file. Being
   under the snapshot prefix, the object is deleted by `SnapshotGc`'s existing prefix
   delete (ADR 0005), so no new retention logic is needed. The occurrence-blob format is
   unchanged.
5. **Derived columns.** `line_count`, and `git_blob_sha` computed as git would
   (`sha1("blob <n>\0" ++ utf8(text))`), so the column keeps its meaning and
   content-addressed deduplication stays possible later.
6. **Missing text** is a `missing_source_text` snapshot warning, replacing
   `missing_git_blob`. A missing commit is no longer a failure mode.
7. **API.** `Document.text` is read from `source_uri` through the object store, and is
   empty when there is none.

## Consequences

- **Indexer-agnostic.** Any SCIP indexer works unmodified. Nothing on the server
  assumes the JVM or git.
- **Stateless roles.** API and worker keep no local state; the mirror volume,
  `HORIZON_GIT_MIRROR_ROOT`, `HORIZON_GIT_TOKEN`/`USERNAME`, the per-repo fetch lock,
  and `modules/git` all go. (`api-client` keeps JGit for the *user's* checkout; that is
  unrelated.) `repo.clone_url` drove nothing else, so it is dropped (V7), along with
  `createIndexUpload`'s `repo.cloneUrl` and the `--clone-url` flags. Older CLIs that
  still send it are rejected by the GraphQL schema.
- **Text matches the index by construction.** It is the same checkout the indexer just
  read, so the dirty-tree mismatch disappears as a category.
- **Text is UTF-8.** SCIP's `text` is a protobuf `string`, so non-UTF-8 files are
  decoded leniently (replacement characters), which is what the API already does to
  mirror bytes today.
- **Larger uploads.** The index grows by the compressed-on-the-wire size of the indexed
  sources. Storage grows per snapshot with no deduplication across snapshots, which
  mostly matters for releases kept indefinitely. Revisit with content addressing
  (keyed by `git_blob_sha`, with a mark-and-sweep GC) only if measurements call for it.
- **Uploads that bypass the CLI** (a raw `createIndexUpload` from another tool) arrive
  without text unless the indexer embedded it. That is visible as snapshot warnings,
  not silent.
- **Trust.** The text shown is whatever the uploader sent. That was already true of the
  index itself: an uploader authorized for a repository could always misrepresent its
  symbols. The mirror only guarded text, not navigation.
- **No transition.** Snapshots ingested before this change have no `source_uri`, and the
  API serves their files as empty text until they are re-uploaded. A mirror fallback was
  planned and dropped: carrying both sources of text was not worth it.
