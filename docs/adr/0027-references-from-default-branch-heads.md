# 0027: Across repositories, a repository's references are its default branch's

- **Status**: Accepted

## Context

`Symbol.references` added up `symbol_document` over every `ready` snapshot. A snapshot is
superseded only by a newer one on its own ref (`supersedePrevious`), so a repository has
one `ready` snapshot per ref that ever uploaded: `main`, each branch, each pull request
(`refs/pull/N/merge`, ADR 0025). A branch is its base plus a few changes, so each of those
snapshots holds nearly every call site `main` has. A repository with ten open pull requests
answered "who calls this API?" with each caller eleven times, in the count and in the
pages.

Retiring the snapshots of refs that are gone would not have fixed that. An open pull
request duplicates `main` exactly as a merged one does.

Definitions and implementations already read less: `DefinitionDataSource` resolves into a
release or the default branch only, and `SymbolImplementationsDataSource` prefers them.
References were the one aggregation across repositories with no such rule.

## Decision

1. **Across repositories, a repository is one snapshot: the head of its default branch.**
   For the scopes `GLOBAL` and `ORGANIZATION`, a posting counts only if its snapshot is
   `ready`, a `branch_head`, and on `refs/heads/<repo.default_branch>`. Each tool indexing
   the default branch has its own head there, and each counts.
2. **Inside one checkout, the answer is the snapshot the question was asked in.**
   `REPOSITORY` reads the snapshot the symbol was reached from
   (`ReferenceScopeFilter.Snapshot`), whatever ref it is on, where it used to read every
   `ready` snapshot of that repository. `DOCUMENT` is unchanged: a document belongs to one
   snapshot. A branch or pull-request snapshot is therefore still fully navigable from
   within, and that is all it is for.
3. **Asked from a branch, the wider scopes still answer from default branches**, the
   asker's own repository included. "Everyone who calls this" should not depend on which
   branch the question came from, and the editor leaves its own repository out anyway
   (`excludeRepository`, ADR 0010).
4. **No fallback for a repository whose default branch has no `ready` snapshot.** It
   contributes nothing across repositories. Picking "the newest branch instead" would make
   the count depend on which job finished last.
5. **One predicate, no schema change**: `Statements.DefaultBranchHead` in
   `SymbolReferencesDataSource`, spelled as `DefinitionDataSource` spells the default
   branch, with `refs/heads/`.
6. **The default branch is GHE's answer wherever GHE is asked.** It was the uploader's
   word for everyone: `horizon upload --default-branch`, `main` when left out, rewritten
   by every upload. An upload token's upload and a signed-in human's already ask GHE
   `GET /repos/{owner}/{name}` for the visibility (ADR 0018); the same answer's
   `default_branch` is now what is recorded (`GheRepository.defaultBranch`), and what the
   upload declares is ignored. An answer without one refuses the upload.
7. **An Actions upload still declares it.** GHE's OIDC token has a claim for the
   repository's visibility and none for its default branch. Having the job hand over its
   `GITHUB_TOKEN` so that Horizon could ask was considered and not taken: every workflow
   would need it, and Actions uploads would start to depend on GHE's API.
8. **`horizon repo register` sets the default branch of a new row only.** An existing row
   keeps its own, as it keeps its visibility. Registering is what an upload token needs
   first, and the first upload with that token records GHE's.

## Consequences

- Reference counts and pages no longer grow with the number of branches and pull requests
  a repository indexes, whether those refs are live or long gone.
- A call site that exists only on a branch or in a pull request is not in a
  cross-repository answer until it reaches the default branch.
- `REPOSITORY` asked from a `release` snapshot is empty, since a release keeps no postings
  (spec §3). It used to return the repository's branch snapshots.
- `repo.default_branch` now decides which snapshot the rest of the organization sees. For
  a repository uploaded with an upload token or by hand it is GHE's. For one uploaded from
  Actions it is the job's word: a workflow that leaves `--default-branch` out on a
  repository whose default is not `main` drops it out of cross-repository references, and
  a job on any branch can name its own branch and so stand for the repository. What that
  job uploads is still held to its own commit and ref (ADR 0025).
- Every upload writes the default branch, so on a repository that uploads both ways an
  Actions upload overwrites what GHE said until the next upload that asks GHE.
- A default branch renamed on GHE is picked up by the next upload. GHE's webhook does not
  carry it over: a delivery can be replayed, and may only hide (ADR 0021).
- A snapshot whose ref was uploaded without `refs/heads/` does not count, as it already
  does not for definitions.
- Implementations still only *prefer* the default branch: an implementor that exists only
  on a branch is listed.
- **Retention is untouched.** The last snapshot of a ref that stops uploading stays
  `ready` indefinitely. It no longer distorts references, but it keeps its storage, and as
  a `ready` consumer it keeps the releases it depends on out of release GC (ADR 0005).
  Retiring it (on GHE's word that the pull request closed or the branch was deleted, with
  an idle limit behind that) is a separate decision.
- Anything new that adds up postings across repositories should take the same one snapshot
  per repository.
