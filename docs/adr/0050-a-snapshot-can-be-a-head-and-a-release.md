# 0050: A snapshot can be a branch's head and a release

- **Status**: Accepted; the items under "To check before accepting" are still open. It
  changes what a tag's upload does in
  [0026](0026-what-may-replace-a-commits-snapshot.md) (decisions 2 and 4), drops the one
  exception of [0038](0038-a-release-keeps-what-a-branch-head-keeps.md), changes which
  consumers [0005](0005-consumption-driven-retention-and-gc.md)'s views count, which
  release it keeps for a package and how long it keeps one, and adds a second way
  for [0030](0030-skipping-an-upload-whose-snapshot-is-there.md)'s job to skip its build.
  It lets a default branch's Actions job name a tag in a mark, where
  [0025](0025-actions-uploads-bound-to-commit-and-ref.md) holds its uploads to its ref.
  Written against the key of [0049](0049-one-snapshot-per-commit.md); under today's key
  `markRelease` takes a tool, as `isIndexed` does.

## Context

A commit has one snapshot, with one `ref` and one `kind`. When a tag is put on a commit
that a branch already uploaded, the tag's upload replaces the snapshot, which becomes a
`release` under the tag's ref (ADR 0026 decision 2). ADR 0026 records the result: "one
snapshot for that commit, a `release` or a `branch_head`, whichever job ingests last."

For a repository that releases by tagging its default branch, each order loses something:

- **The tag's upload last.** The commit's snapshot is no longer a head of the default
  branch, and the head before it was superseded when this one became `ready`. The
  default branch has no `ready` head until its next upload. Until then the repository is
  missing from references across repositories (ADR 0027), from text search (ADR 0039)
  and from `packageDependents`, which all read that head.
- **The branch's upload last.** The release becomes a `branch_head`, which the next
  upload on the branch supersedes and retention drops. Consumers of that version then
  resolve approximately.

Both jobs also build and upload an index of the same commit, and the second ingest
deletes the first.

Two facts shape what can be done about it:

- **A release and a head store the same data** (ADR 0038), except that a release records
  no `package_consumed_by`. Text search is the other difference: only a branch head's
  ingest adds texts to it.
- **The two jobs' indexes need not be the same.** A build that takes its version from
  git (sbt-dynver, scip-go's module version, a registry that names its newest reachable
  tag) gives the commit a release version only once the tag exists. An index the branch's
  job built before that carries another version in every symbol it defines, and no
  consumer of the release matches it exactly. Not measured on a real repository yet.

### Options considered

1. **Two snapshots of the commit, with the kind in the key.** Every reader that names a
   commit has to choose between them again, which ADR 0049 removes for tools, and a
   tagged head's occurrences and postings are stored twice.
2. **A third `kind`.** Every reader of `kind` learns a third value, and `ref` still names
   one of the snapshot's two refs.
3. **Refs in a table of their own**: a snapshot is the head of several branches and the
   release of several tags. It is the general model, and would also give a branch at the
   head of `main` a head of its own. Every read of `snapshot.ref` and `kind` changes.
   Not needed for this, and not ruled out for later.
4. **Mark from GHE's webhook when a tag is created**, with no job at all. Which tags are
   releases, and which version one is, is the workflow's to say, and a missed delivery
   would be a missed release.
5. **A release mark on a branch head.** Chosen.

## Decision

1. **A branch head may carry a release.** `snapshot.release_ref` is the tag, null for
   every other snapshot:

   | `kind` | `ref` | `release_ref` | The snapshot is |
   | --- | --- | --- | --- |
   | `branch_head` | the branch | null | the branch's head |
   | `branch_head` | the branch | the tag | the branch's head and the tag's release |
   | `release` | the tag | null | the tag's release |

   A snapshot is a release when its `kind` is `release` or it has a `release_ref`.
   Resolution's exact and approximate steps, the implementations ranking and `isIndexed`
   ask it that way. A pull request's snapshot never carries one.

2. **A head that carries a release becomes that release when it stops being a head.**
   Three things end a head: a newer snapshot on its ref (`supersedePrevious`), the ref
   going away (`RefRetirement`) and idleness (`SnapshotGc`). Each marks a plain head
   `superseded`, as today. One with a `release_ref` stays `ready`, with `kind` `release`,
   the tag as its `ref`, no `release_ref`, and a first `kept_until` (decision 7).

3. **Only a tag's upload replaces the contents of a snapshot that carries a release, and
   no upload takes a mark away.** ADR 0026 still decides which upload wins; this decides
   what winning means.
   - **A tag's upload**, where the commit's snapshot is a branch's and is `ready` or
     being written: the snapshot is replaced by the tag's index and keeps its `ref` and
     its protection, with the tag as `release_ref`. The tag's index is the one that has
     to win, because its version is the release's. Any other snapshot of the commit (a
     pull request's, a `failed` or `superseded` one, a release) is replaced by a plain
     release, as today.
   - **A branch's upload**, where the commit's snapshot carries a release and ADR 0026
     would let it replace: it takes the head and leaves the contents. The snapshot gets
     the upload's `ref` and protection and `kind` `branch_head`, the tag stays or
     becomes its `release_ref`, and the ref's previous head ends (decision 2). The job
     ends `ready` without ingesting, with a note, as a kept upload does (ADR 0026
     decision 7).
   - A pull request's upload is unchanged: it replaces only its own.

4. **A job can mark a release without building an index.**
   `markRelease(owner, name, commitSha, ref, packages)` names the tag as `ref`.
   `packages` is what the release publishes, each package's name and version. Two
   callers may ask:
   - **The tag's job**, authorized exactly as the release's upload would be (ADR 0030
     decision 3).
   - **The default branch's job, for its own commit**, authorized as the upload of
     `refs/heads/<default_branch>` at that commit would be. An Actions token names the
     branch and the commit and nothing of a tag (ADR 0025), so the tag is the job's
     word. The snapshot it marks has to be the default branch's head.

   A mark from the default branch adds time and no reach. The exact step already reads
   that head, and the contents are the branch's own upload, which the same job could
   make. No other branch may mark: its head is not read across repositories, and a
   mark would make it so.

   It sets `release_ref` when:
   - the commit has a `ready` snapshot that is a branch's head, not a pull request's;
   - and that snapshot provides every listed package at the listed version.

   It answers `true` then, and when the snapshot already is that tag's release. Otherwise
   it answers `false` and changes nothing. A tag's job then builds and uploads
   (decision 3). A default branch's job has nothing more it may do, and the commit is
   a release only if a tag's job uploads one. An empty list is refused: nothing would
   have been checked.

   **The packages need not share a version.** A repository that publishes many
   artifacts, each at the version it last changed at, lists them all, and its one
   snapshot is the release of every one of them.

   `horizon indexed --packages <file>` asks it for a release, with a name and a version
   on each line of the file. `--release-version <version>` is the short form for a
   repository of one version: every package the snapshot provides, at that version.
   Without either the command asks `isIndexed`, as today. The default branch's job
   names the tag with `--ref`, since its own ref is the branch, and asks after its
   upload is `ready` (`horizon upload --wait`).

5. **Every snapshot is ingested the same way, and consumption is read from heads.**
   - A release records `package_consumed_by` like a head, so a snapshot can gain or
     lose a head without being ingested again. That ends ADR 0038's exception.
   - `unprovided_package` and `droppable_release_snapshot` count only consumers whose
     `kind` is `branch_head`. That is what they counted already, since no release
     recorded any.
   - Text search is unchanged: a text is added at a branch head's ingest.

6. **A release is kept for a package only when the exact step would choose it.**
   `droppable_release_snapshot` keeps a release while a head consumes a package it
   provides. It now also asks that no default branch's head, and no release indexed
   later, provides that package at that version: resolution takes those first (spec §2
   step 3), so this one would never be read for it.
   - The releases of a repository of many packages share most of them. Without this
     rule, one consumer of a package that did not change for a year keeps every release
     of that year.

7. **A release is kept two weeks at a time.** A version is published before it is used,
   so a release has to outlive the wait for its first consumer.
   - `snapshot.kept_until` is set one `releaseGracePeriod` ahead when a snapshot becomes
     a release only: when it is ingested as one, or when it stops being a head
     (decision 2). Until then it is kept whatever it provides.
   - When that time has passed, `SnapshotGc` asks decision 6's question once. If a head
     consumes a package the release would be read for, `kept_until` moves one period
     on. If none does, the release is retired.
   - Nothing is asked in between. A release whose last consumer left stays until its
     date, and one that was consumed only between two checks is not kept by that.
   - `releaseGracePeriod` defaults to 14 days, where it was an hour
     (`HORIZON_GC_RELEASE_GRACE_PERIOD`). It is one setting for the deployment, not one
     for each repository.

## Consequences

- **What gets easier**
  - At a tagged head, neither job's order loses anything:

    | Order | Today | With this |
    | --- | --- | --- |
    | Branch, then tag, same version | Release; no head | Both, one ingest |
    | Branch, then tag, other version | Release; no head | Both, tag's index, two ingests |
    | Tag, then branch | Release lost, or no head | Both, tag's index, one ingest |

  - A repository whose index does not depend on the ref uploads once per commit, and its
    tag's job is one request.
  - A repository that publishes from its default branch's job needs no job on the tag:
    it uploads, then marks.
  - A release is no longer replaced by a branch's job at its commit, protected or not.
    ADR 0026 left that open for unprotected tags.
- **What gets harder**
  - **The head of a tagged commit shows the tag's index**, built by another run of the
    workflow. The branch's job cannot replace it, by a retry or otherwise. The tag's can.
  - **Whoever can push a tag and run its job decides that commit's contents** until
    another tag's upload. Before, a protected branch's upload took them back.
  - **The default branch's job says which of its commits are releases, and under which
    tag.** Horizon does not ask GHE whether the tag exists or points there. What the
    job gains is that the snapshot is kept. A wrong name is shown as the release's and
    becomes its `ref`.
  - **A commit marked from the default branch is re-indexed only by a tag's job**
    (decision 3). A repository with no such job cannot replace its contents.
  - **Two weeks of releases are kept whole.** Every release made in that time is kept
    in full, although most of what it provides is also in the next one. For a
    repository that releases several times a day that is hundreds of snapshots.
  - **A version nobody uses within two weeks is dropped**, and a consumer that moves to
    it later resolves approximately. Every release now lives at least that long, a
    library's and a Maven artifact's included, where it was an hour.
  - **A release outlives its last consumer by up to two weeks**, since it is only asked
    about when its date comes.
  - **Marking needs the branch's index to carry the release's versions.** A branch job
    that ran before the release was published wrote the versions before it, the mark
    is refused, and the tag's job uploads.
  - **A release that takes a head is not fully in text search.** The files new in its
    commit are found only after the branch's next upload.
  - **A marked release's raw index expires.** The branch's upload was staged under the
    30-day prefix, not the permanent one a release's is (spec §3). Nothing reads a raw
    upload back today.
  - **A snapshot names one tag.** A second tag on the commit replaces the first's name,
    as its upload does today.
- **Invariants**
  - The contents of a snapshot that carries a release come from a tag's upload, or from
    a branch's that `markRelease` checked.
  - A mark is given to a tag's job, or to the default branch's for its own head. Never
    to another branch's or a pull request's.
  - Anything that ends a head asks whether it carries a release.
  - `kind = 'release'` no longer finds every release.
  - Anything new over `package_consumed_by` counts heads only.

## To check before accepting

- The version at a tagged commit, on a library that takes it from git and on the model
  registry: what the branch's index claims, and how often `markRelease` would refuse.
- What two weeks of releases cost for the model registry: the rows and objects of one
  of its snapshots, times its releases in that time.
- That retention sees a registry's consumers at all. They name the bundle's package,
  and the release provides the namespaces': ADR 0051 has the two views read through a
  copy, and without that every such release is retired at its first check.
- On a deployment, which releases decision 6 would newly drop. A library indexed both
  from its repository and from its Maven artifact is the likely case.
- How often a tag's job finishes before the branch's, which is the order that leaves the
  text-search gap.
- That no deployment has a release with `package_consumed_by` rows, so the views' change
  is the no-op it should be.
- Whether a workflow relies on a protected branch's re-upload replacing a release.
- That another branch cannot get a mark by calling itself the default one. An Actions
  upload's declared `defaultBranch` is recorded on the job's word (ADR 0027), and the
  mark reads `repo.default_branch`.
- Clients that show `Snapshot.kind`: a head with a release reads `BRANCH_HEAD`, and
  needs `Snapshot.releaseRef` beside it.

## As implemented

- The migration is `V20__release_mark.sql`; `markRelease` is `ingest.ReleaseMarks`, and
  the one statement for a head that ends is `ingest.HeadEnding`.
- **`markRelease` takes an input object**, as `isIndexed` does, and a second way to say
  what the release publishes: `version`, which is what `--release-version` sends, since
  the CLI does not know the snapshot's package names. Its `ref` has to be a tag
  (`refs/tags/…`): a branch's job naming its own branch would otherwise be authorized as
  "the tag's job" and make its head one resolution reads.
- **A release's first `kept_until` is given by `SnapshotGc`'s next pass**, not at the
  moment a snapshot becomes a release (decision 7). The period is then the worker's
  setting alone: an ingest, and the webhook that ends a head in the api, need not know
  it. Releases that existed before the migration get their first period the same way.
- **A tag names one snapshot** (`ingest.ReleaseTags`). When a snapshot becomes a tag's
  release, by an upload or a mark, another head that carried the tag stops carrying it
  and another plain release of the tag is superseded, as a moved tag's previous release
  always was.
- **A branch's upload waits for a release that is still being written.** Decision 3 has
  the branch take the head of a snapshot that carries a release; while a running job is
  still ingesting that release, the branch's job goes back to the queue without spending
  an attempt and asks again ten seconds later (`IngestJobs.defer`,
  `SnapshotPlacement.Waits`). It takes the head once the release is `ready`, and ingests
  in its place if that ingest failed. So `ready` always means the commit can be read, a
  mark asked right after `horizon upload --wait` finds the snapshot, and the two jobs
  never delete each other's row in turn. `--wait` on the branch then lasts as long as the
  tag's ingest. A release no job is writing any more (its worker died, its job waits to be
  retried) is replaced like any abandoned ingest, and the tag's job keeps the branch's
  head when it runs again.
- **A tag's upload that kept a branch's head gives it up** if a newer head became `ready`
  on that branch while the tag's index was being ingested: it is then the release alone.
  Otherwise the tag's job, finishing late, would take the branch back to the tagged
  commit.
- Clients that show `Snapshot.kind` were not changed. `Snapshot.releaseRef` is there for
  them; the MCP and LSP queries do not ask for it yet.
