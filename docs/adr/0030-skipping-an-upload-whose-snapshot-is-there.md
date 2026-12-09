# 0030: An uploader may ask whether its upload's snapshot is already there

- **Status**: Accepted (asked without a tool since [0049](0049-one-snapshot-per-commit.md); a release mark instead of a build by [0050](0050-a-snapshot-can-be-a-head-and-a-release.md))
- **Extends**: [0020](0020-upload-credentials-read-job-progress-only.md), what an upload
  credential may read

## Context

A sync repository (ADR 0029) indexes a list of repositories on a schedule. Most nights most
of them have not changed, and each one still costs a clone, a build and `scip-java index`,
minutes of runner time, to produce an index of a commit Horizon already has. The upload
itself is the cheap part; re-ingesting the same commit replaces its snapshot for nothing.

A job can tell nothing has changed before it builds anything: the commit it would upload is
known from `git ls-remote`, and a snapshot is keyed by `(repo, commit, tool)`. Hashing the
index instead would mean building it first, which is the cost to avoid, and would not even
work: the aggregated index's document order is nondeterministic (scip-notes §1), so the
same commit gives a different file each time.

What was missing is a way for the uploader to ask. An upload credential reads nothing but
its job's progress (ADR 0020).

## Decision

1. **`isIndexed(input)`** is a query that takes what `createIndexUpload` takes, less the
   size and the default branch: the repository (`owner`, `name`), `commitSha`, `ref`,
   `kind`, `toolName` and an upload token's `gheToken`. It answers `true` when there is a
   `ready` snapshot of that repository, commit and tool, with that ref and kind, and
   `false` otherwise.
2. **The same ref and kind, not only the same commit.** A tag on a commit `main` already
   indexed still has its release to upload, and a commit indexed from a branch is not the
   default branch's head. A snapshot still being ingested, or `failed`, is not there: the
   answer is about what an upload would leave, and asking again after it settles is cheap.
3. **It is authorized exactly as the upload would be** (`IngestResolver.authorizeUpload`):
   an Actions token for its own commit and ref (ADR 0025), a sync repository's job
   (ADR 0029), an upload token with its GHE token, or a human GHE lets push. A caller who
   could not make the upload is refused before the database is read, so the answer tells
   nobody anything they could not have learned by uploading. The repository is the one the
   authorization found, by GHE's id, or by name for a row no upload has given one (ADR
   0023).
4. **It is the one read beyond ADR 0020 an upload credential gets**: a yes or a no about
   the upload it may make, never a snapshot, a document or an id. CI bearers may call it,
   as one of the four ingest control-plane fields.
5. **`horizon indexed`** asks it with `horizon upload`'s own options, less the index, and
   the same defaults: the repository, ref, commit, kind and credential are found the way
   the upload would find them. It exits 0 if the snapshot is there and 1 if not. An error
   also exits 1, so a workflow that builds unless the check passes builds when in doubt.
6. **Nothing is skipped by the server.** An upload of an indexed commit is accepted and
   replaces as before (ADR 0026); skipping is the job's choice, and `--force`-style
   re-indexing is simply not asking.

## Consequences

- A sync job checks each repository before cloning it, and builds only what changed or was
  never indexed. A repository's own push-triggered job gains little: each push is a new
  commit.
- A new version of the indexer, or a fix to the build, does not re-index a commit that is
  already there. Re-indexing is uploading without asking.
- On the default branch and for releases, skipping loses nothing: GC never retires the
  default branch's head for idleness, and a release's retention does not depend on uploads
  (ADR 0005, 0028). **On any other branch it does**: idle retention counts from the
  snapshot's `indexed_at`, which only an upload resets, so a branch indexed by a job that
  always skips is retired after `branchIdleRetention` (ADR 0028). Such a job should not
  ask, or should upload anyway once in that window.
- A snapshot that GC dropped, or whose ingest failed, reads as not there, and the next run
  uploads it again, as it should.
- Two jobs that ask at the same time both hear `false` and both upload. The second
  replaces the first, as any CI retry does.
