# 0026: What a protected ref uploaded, a branch or a pull request does not replace

- **Status**: Accepted (what a tag's upload and a branch's do where a release is involved, by [0050](0050-a-snapshot-can-be-a-head-and-a-release.md); the key has no tool since [0049](0049-one-snapshot-per-commit.md))
- **Narrows**: spec §4 item 5 and [0002](0002-streaming-ingest-and-atomic-snapshot-flip.md),
  "a re-upload replaces"

## Context

A snapshot's key is `(repo, commit, tool)`, without the ref, and a re-upload of the same
commit replaces it, `ref` and `kind` included. That is what makes a CI retry clean. It also
means every job that uploads a commit replaces what any other job uploaded for it, and a
commit can be on many refs.

ADR 0025 holds an Actions upload to the commit and ref its job ran for. Two things get
past that:

- **A branch at the same commit.** Creating a branch at the head of `main` makes GHE start
  a job for that commit on that branch, if the workflow runs on every branch. Its upload
  is truthful, and replaced the snapshot `main` uploaded. It is the same workflow at the
  same commit, but not the same run: another cache scope, other `workflow_dispatch`
  inputs. Whichever job ingested last decided what the head of `main` showed, and under
  which ref.
- **A pull request.** Its job's commit is not checked at all (ADR 0025 item 3), so it
  could name any commit in the repository.

What separates the uploads is already in hand. An Actions token's `ref_protected` claim is
GHE's signed word that the job ran on a ref GHE protects, and a pull request's upload is
filed under a ref that says what it is.

## Decision

1. **A snapshot remembers whether it came from a protected ref.**
   `index_upload.from_protected_ref` (V10) is set at `createIndexUpload` from the Actions
   token's `ref_protected`, and the worker copies it to `snapshot.from_protected_ref`. It
   is `false` for a pull request's job whatever the token says, for an upload token, for a
   human, and for every snapshot that existed before.
2. **A snapshot from a protected ref is replaced only by an upload from a protected ref,
   or from a tag** (`SnapshotRequest.replacesProtected`). A tag counts because a release
   has to be able to take the commit `main` already indexed, and tags need not be
   protected (ADR 0025 item 4). Without it, tagging the head of a protected `main` would
   leave the release unindexed.
3. **A pull request's upload replaces only its own pull request's snapshot**: one with the
   same `refs/pull/N/merge` ref. Any other snapshot of that commit stands, protected or
   not, because the pull request's commit is the one thing GHE did not vouch for.
4. **Everything else replaces as before.** Unprotected branches replace one another, a
   protected upload replaces anything, and two protected uploads of one commit, `main`'s
   and a protected tag's, still replace each other.
5. **A snapshot stands while it is `ready` or still being written** (`pending`,
   `ingesting`). An ingest in flight has to count: otherwise deleting its row fails its
   job, and doing that on each of its retries fails the job for good and leaves the
   replacement standing. A `failed` or `superseded` snapshot is nobody's answer and is
   replaced like any other.
6. **It is decided where the replacement happens, in one transaction**
   (`SnapshotWriter.replaceSnapshot`). The delete skips a snapshot that stands against the
   upload, and the insert then meets it on the unique key (`ON CONFLICT DO NOTHING`), so
   the check and the write cannot be raced apart. It is keyed as the snapshot is, by the
   tool name in the index, not the one the upload declared.
7. **The upload that is turned away is not an error.** Its job ends `ready`, pointing at
   the snapshot that was kept, with nothing ingested and a note in `last_error` saying why
   (`IngestSummary.KeptNote`). `horizon upload --wait` prints the note and exits 0. The
   commit is indexed, which is what the job was for, and creating a branch at the head of
   `main` should not turn its CI red.

## Consequences

- What `main` uploaded stays until `main` or a tag uploads that commit again. The order in
  which a branch's job and `main`'s job finish no longer decides whose index is shown: a
  commit first indexed from a branch or a pull request is replaced by `main`'s job when it
  arrives, and never the other way round.
- A release is guarded as far as its tag is. From a protected tag it is replaced only by a
  protected ref or another tag. From an unprotected tag it is an unprotected snapshot, and
  a branch job at the same commit replaces it, turning it into a `branch_head` that
  retention then drops. Protecting release tags on GHE is what closes that, and is now a
  choice, not a requirement.
- Tagging the head of `main` still leaves one snapshot for that commit, a `release` or a
  `branch_head`, whichever job ingests last. That was so before and is a property of the
  key. Where the tag is protected and `main` is not, the release stays whatever the order.
- The tag and pull-request rules read the upload's `ref`. For an Actions job that is the
  token's. An upload token or a human names its own, and so can claim a tag's standing.
  That is deliberate: manual and token uploads are not what this guards against (ADR
  0025), and before this ADR they replaced everything.
- The protection lasts as long as the snapshot. If a repository later stops protecting the
  ref, its jobs can no longer replace the snapshots it uploaded while it did, short of a
  tag.
- Snapshots from before V10 are unprotected until a protected job uploads their commit.
- A new snapshot still supersedes the `ready` one on *its ref*, whatever either was
  uploaded from (`supersedePrevious`). An Actions job cannot name a ref it did not run on,
  so only an upload token or a human can aim that at `main`.
- Anything new that removes or hides a snapshot on an upload's say-so should ask what this
  asks: what was the snapshot uploaded from, and what is the upload?
