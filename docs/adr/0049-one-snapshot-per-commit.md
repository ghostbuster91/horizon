# 0049: A commit has one snapshot, and `horizon upload` merges a job's indexes

- **Status**: Accepted. It supersedes decision 5 of
  [0044](0044-indexes-from-scip-go.md) (the declared tool) and answers two of its open
  items, changes what [0030](0030-skipping-an-upload-whose-snapshot-is-there.md)'s
  `isIndexed` is asked with, and replaces spec §4 item 5's key. The items under "To check
  before accepting" were not run on a real pair of indexes.

## Context

A snapshot is unique per `(repo, commit, tool)` (spec §4 item 5). The tool is in the key
so that two indexers can upload for one commit, each from its own job: each keeps its own
`ready` head on a ref (`supersedePrevious`), and `SnapshotGc` ranks heads per tool.

Nothing that reads a snapshot knows about tools. A `horizon:` URI, the viewer's URL, the
browser extension, `nearestSnapshot` and the MCP tools' `revision` all name
`(repo, commit, path)`. With two snapshots of a commit they take the one indexed last:

- **One language navigates.** Both snapshots hold every tracked file as text (ADR 0033),
  so a file opens either way, and only the snapshot whose index named it has occurrences
  for it. ADR 0044 left this open for a repository with Java and Go.
- **A repository's own symbols do not cross to the commit's other snapshot.** A sentinel
  symbol resolves only inside the snapshot asking (spec §2 step 2). One with the build's
  coordinates, which an sbt build gives every project (notes §11), is found by the exact
  step, but in a release or the default branch's head, not in this commit's other
  snapshot. Generated code and the unpublished model it came from would be in two
  snapshots (ADR 0048), and the one would not find the other, or would find it as the
  default branch has it.
- **The two can be at different commits.** One indexer fails, or runs only when its files
  change, and the nearest indexed ancestor then differs per tool.
- **A tool that stops uploading keeps its head.** The default branch's head is never
  retired (ADR 0028), so a repository that drops a language keeps that snapshot `ready`,
  and counted across repositories (ADR 0027), for good.

### Options considered

1. **Make every reader tool-aware.** Choose a snapshot per file, resolve across the
   snapshots of a commit, find a nearest snapshot per tool. It touches resolution, every
   entry point that names a commit, and the LSP, and it still needs a rule for the two
   being at different commits.
2. **Merge the indexes, keep the key, name the snapshot by the first tool.** No schema
   change. But the name then says `scip-java` for a snapshot with Smithy in it, and
   changing the order of the indexes makes a second snapshot beside the first instead of
   replacing it.
3. **One snapshot per commit.** Chosen. Its cost is the rule that every indexer of a
   repository runs in the job that uploads.

## Decision

1. **A snapshot is unique per `(repo_id, commit_sha)`.** Everything keyed or scoped by
   the tool follows:
   - `SnapshotWriter` finds the snapshot to replace by repository and commit, and
     supersedes the previous `ready` head of the ref whatever made it. What may replace
     what is unchanged (ADR 0026).
   - `SnapshotGc` ranks a ref's heads per `(repo, ref)`, and matches a snapshot being
     written to its running job by repository and commit.
   - `isIndexed` answers for the repository, commit, ref and kind. `horizon indexed` no
     longer needs to know a tool before there is an index.
   - `nearestSnapshot` and `snapshot(revision)` have one snapshot per commit to find.

2. **The migration keeps one snapshot of a commit that has several**: a `ready` one over
   any other, then the one indexed last. The others are deleted with everything that
   cascades from them. Their objects stay in the bucket: a migration cannot reach it.

3. **A snapshot's tools are a list, and describe it only.** `snapshot_tool
   (snapshot_id, name, version)` replaces `snapshot.tool_name` and `tool_version`, and
   `Snapshot.tools` replaces `Snapshot.tool` (no persisted query reads it). Nothing may
   key, scope or choose by a tool again.

4. **`horizon upload` takes `--index` more than once and uploads one index.**
   - The merged index is one metadata and every index's documents and external symbols.
     The fill already rewrites the index (ADR 0014), so this is the same pass over each
     file in turn. The tracked files no index names are added once, and
     `untrackedPaths` is the list over all of them.
   - **An index rooted below the checkout is rebased onto it.** An indexer run in a
     subdirectory (a Go module, a service of a monorepo) writes paths relative to that
     directory. The CLI already tells the source root from an index's `project_root`
     (`CheckoutSources`' `root` and `base`), and today leaves the paths as they are, so
     such a snapshot's files are named from the module and no code host has them there.
     Each document's `relative_path` is now written from the source root, and the merged
     index's `project_root` is the source root. The tracked files added, and
     `untrackedPaths`, are named from the source root too.
   - When an index's `project_root` is not on this machine (built in a container that
     mounted the checkout elsewhere), the CLI cannot tell where it was rooted.
     `--index <file>=<directory>` says where. Without it:
     - a single index is taken as rooted at the source root, as it is today, so the
       uploads that work now keep working;
     - with several indexes the upload is refused. A wrong guess there does not fail: in
       a repository with `abc/def/` at the root and a Go module in `native/` holding its
       own `abc/def/`, the module's files would be looked up, and their text filled, from
       the root's directory of the same name.
   - A `project_root` that is on this machine and not at or under the source root is
     refused.
   - **A path two indexes name, after rebasing, is one document.** A cross-built
     library indexed at two Scala versions, or for two platforms, names its shared
     sources in both indexes, each with that build's symbols. The CLI writes one
     document for the path, with the occurrences and symbols of both:
     - an occurrence both have, with the same range, symbol and roles, is written once;
     - `local` symbols are numbered per document and per index (notes §7), so one
       index's are renumbered clear of the other's;
     - ingest still gets one document for a path, and is not changed.

     It is refused when the two indexes are not the same tool's, when the two documents
     differ in language, or when both carry text and the texts differ. Two tools
     claiming one file is a wrong root, not a cross-build.
   - `createIndexUpload` takes `tools`, each index's tool name and version, staged on the
     upload and recorded by ingest. For an upload that bypassed the CLI and sent none,
     the list is the one tool the index's metadata names.

5. **All of a job's indexes, or nothing.** If an index given to `horizon upload` is
   missing, unreadable or refused, the command fails before `createIndexUpload` and the
   commit is not uploaded. A commit's snapshot is never one language short of what the
   job meant to send.

6. **The declared tool is gone**, with nothing kept for the CLIs already installed.
   `createIndexUpload`, `isIndexed` and the artifact indexer's upload lose `toolName`,
   `index_upload.tool_name` is dropped, and `horizon upload` and `horizon indexed` lose
   `--tool`. The worker no longer compares a declared tool with the index
   (`ToolMismatch`): that check kept two copies of the key in step, and the key has no
   tool in it now.

## Consequences

- **What gets easier**
  - Every reader has one view of a commit, with every language's documents in it. A
    repository with Java and Go navigates in both.
  - A repository of several modules, each indexed in its own directory, uploads them as
    one snapshot with paths a code host and an editor's checkout agree with. That is the
    other item ADR 0044 left open.
  - A repository's own symbols resolve across languages by the local step of spec §2,
    which is what ADR 0048 needs for an unpublished model. Its build-step merge becomes
    two `--index` arguments.
  - A language a repository drops leaves with the next upload on the ref. No head
    outlives its indexer.
  - `horizon indexed` asks about a commit. A sync job (ADR 0029, 0030) needs no tool
    name to decide whether to build.
- **What gets harder**
  - **Every indexer of a repository runs in the job that uploads.** The job is as slow
    as its slowest indexer, and one failing indexer holds back every language's
    snapshot of that commit (decision 5). Readers then stay on the newest indexed
    ancestor, which is what they do for any commit that was not indexed.
  - **Two jobs, one per language, now replace each other.** Each upload is a complete
    snapshot of the commit as far as Horizon can tell, so the last one wins and the
    other language's navigation is gone until its job runs again. Nothing refuses it:
    it looks like a retry. The snapshot's `tools` is where it shows.
  - **Horizon cannot tell a dropped language from a forgotten `--index`.** Decision 5
    guards the indexes the job named, not the ones it should have.
  - **The CLI and the server change together.** An older CLI's upload names `toolName`,
    which the new server's schema does not have, and a newer CLI's leaves it out, which
    the old server requires. Either is refused, so every job's CLI is upgraded with the
    server, and a workflow that passes `--tool` has to stop.
  - **A subdirectory's index changes its paths.** A repository that uploaded one gets
    paths from the repository's root with its next upload, and the `horizon:` URIs and
    viewer links of the old paths end with the old snapshot.
  - A second index costs the fill a second pass, and the upload is the size of both.
  - **A position in a file two builds share holds a symbol for each build.** Hover,
    go-to-definition and find-references answer for one of them. With the builds'
    packages aliased (ADR 0051) the answer is the same whichever it is. Without, the
    references are one build's.
  - **Two indexes of one tool with a wrong root are merged, not refused.** Two Go
    modules given the same directory both name `main.go`. The text check catches it
    only where the indexes carry text.
- **Invariants**
  - One snapshot per repository and commit. Anything new that writes a snapshot replaces
    the commit's, under ADR 0026's rules.
  - A snapshot's tools are for display and diagnosis. No lookup takes one.
  - A document belongs to one tool. Several indexes of that tool may name it, and the
    snapshot has it once.

## To check before accepting

- Whether any deployment has a commit with two tools' snapshots, and so objects the
  migration would leave behind.
- Which workflows pass `--tool`, to `horizon upload` or `horizon indexed`, and would fail
  on the new CLI: sync repositories' (ADR 0029) are the likely place. And that nothing
  outside this repository reads `Snapshot.tool`.
- Rebasing on a real pair: a Go module in a subdirectory beside a JVM build at the root,
  uploaded with two `--index`, with the module's files opening at their repository
  paths.
- Merging on a real cross-build: one library indexed at two Scala versions, uploaded
  with two `--index`. Our scip-java fork's sbt plugin leaves Scala.js and Scala Native
  projects out, so that one run writes no second shard for a shared source. Indexing
  those platforms is a change there first. Measured on Horizon's own build: 1,330
  documents, no path twice, the shared `api-queries` sources named under the JVM
  artifact only, and the Scala.js modules not indexed at all.
- The artifact indexer (ADR 0037): its uploads are one index each, so nothing should
  change for them. Its claim's upload is a mutation of its own,
  `createArtifactIndexUpload`, which declares a `toolName` as `createIndexUpload` does
  and stages the upload through the same `IndexUploads.create`. So `horizon indexer` is
  upgraded with the server, as every job's CLI is.

## As implemented

- The migration is `V18__one_snapshot_per_commit.sql`. Beside decision 2 it supersedes
  every `ready` snapshot of a ref but the one indexed last: two tools could each hold a
  head of one ref at different commits, and a ref has one head.
- The staged list is `index_upload_tool`, and `createIndexUpload` takes
  `tools: [{ name, version }]`.
- The merge is `ScipIndexMerge` (`scip-index`), which `ScipTextFill` is now one input of.
  Several indexes are read twice: a first pass over the paths, a second that writes, and
  holds a document two indexes name until its last peer arrives.
- Where the ADR is silent:
  - a `project_root` that is not a `file://` URI is treated as one not on this machine;
  - a single index rooted in a subdirectory is rebased too, and the tracked files added
    are then the whole source root's;
  - two documents of one path that count columns in different `position_encoding`s are
    refused, a fourth refusal beside the three of decision 4;
  - "the same tool" compares names, not versions; a global symbol both indexes describe
    keeps the first description and the relationships of both; the merged metadata is
    the first index's, with `project_root` the source root;
  - `--no-fill-text` with several indexes still merges and rebases them, and leaves out
    their text and the other tracked files.
- Run on Horizon's own index given twice: 1,342 paths named by both, each written as one
  document, and a snapshot with the documents and postings of the index given once. The
  fork has since stopped leaving Scala.js and Scala Native projects out ("To check before
  accepting"), and describes a source two platforms share once for each: the other
  projects' descriptions are variants its own aggregator folds into the JVM project's
  document, so one run still writes one document for the path, with a symbol for each
  build at every position. The cross-build merge of this ADR, two indexes that each
  describe a shared source, was not run.
