# 0025: An Actions upload is for the commit and ref its job ran for

- **Status**: Accepted (what an upload may replace once it is let in is
  [0026](0026-what-may-replace-a-commits-snapshot.md); a sync repository's job, which
  uploads for other repositories and is not bound to its own commit and ref, is
  [0029](0029-sync-repository-uploads-for-its-organization.md))
- **Narrows**: what an Actions OIDC token authorizes in
  [0007](0007-auth-and-acl-model.md) item 2 ("matched to the target repository") and
  [0018](0018-repository-visibility-from-ghe.md) item 2

## Context

Every job in a repository can mint an OIDC token whose `repository` claim names that
repository: a workflow on any branch, at any commit. Horizon checked that claim, took the
visibility and GHE's id from the token (ADR 0018, 0023), and believed the mutation for
everything else: `commitSha`, `ref` and `kind`.

So a job on a feature branch could upload an index *as* the head of `main`. An index and
its source text are whatever the job sends (ADR 0014), so a job that got its flags wrong,
or a workflow that passed them from somewhere it should not, decided what everyone's
go-to-definition and file view showed for a commit it never ran for.

The token already says which run it belongs to. `sha` and `ref` are the commit and ref GHE
started the job for. Neither was read.

Who this is about: CI. Uploads are made by jobs, and the question is whether a job can
say it is another job. Someone uploading by hand with their own login, or an upload token
an operator issued, names its own commit and ref as before, and is not a case this guards
against.

## Decision

1. **`sha` and `ref` are required claims.** A token without either is refused like any
   other invalid token (`OidcError.MissingShaClaim`, `MissingRefClaim`), as one without
   `repository_visibility` or `repository_id` is.
2. **An Actions upload names the token's ref and commit** (`OidcClaims.covers`).
   `createIndexUpload` compares its `ref` with `ref` exactly, since git refs are
   case-sensitive, and its `commitSha` with `sha`, ignoring case since commit ids are hex.
   A mismatch refuses the upload before the `repo` row is touched. The token is not then
   tried as an upload token: GHE signed it, and it is for a different upload.
3. **A pull request's job is held to its ref, not its commit.** GHE starts a
   `pull_request` job for the pull request's *merge* commit, under `refs/pull/N/merge`.
   That commit is in nobody's history, so indexing it helps no one; the commit worth
   indexing is the pull request's head, and the token has no claim for it. So for a token
   whose `event_name` is exactly `pull_request`:
   - the upload's `ref` must still be the token's, `refs/pull/N/merge`. It cannot be filed
     under a branch's name, its own branch's included;
   - its `commitSha` is taken on the job's word;
   - its `kind` must be `branch_head`. A pull request is not a release.

   What an unchecked commit can do is bounded where the snapshot is written: a pull
   request's upload replaces nothing another ref uploaded (ADR 0026). `pull_request_target`
   runs for the base branch's commit, which its `sha` does name, and is held to it like
   any other job.
4. **A release needs nothing more.** Any job that is not a pull request's may upload
   `kind: RELEASE` for its own commit and ref, whether or not GHE protects the ref.
   Requiring a protected ref was considered and dropped: it made every repository set up a
   tag ruleset before its first release could be indexed, to guard against something
   Horizon does not otherwise defend, an insider with write access.
5. **`finalizeIndexUpload` holds the token to the same things**, against the upload's own
   row, so a job on one ref cannot finalize what a job on another created. Its refusal
   stays the one that does not say whether the upload exists.
6. **Reading a job's progress is not held to this.** `ingestJob` names no upload, and a
   bearer gets nothing from it but progress (ADR 0020).
7. **Upload tokens and signed-in humans are unchanged.** Neither has a job GHE vouches
   for. Both still name their own commit, ref and kind.
8. **The CLI uploads the commit that is checked out** (`CheckoutCommit`). `--commit`
   defaults to the checkout's `HEAD`, read with JGit, for every uploader: an index is of
   the commit it was built from. `GITHUB_SHA` was the default before and is the same
   commit in a job that checked out what it was started for. Where it is not, the old
   default filed an index under a commit it was not built from and nothing noticed; now
   the server refuses it against the token. `GITHUB_SHA` remains the fallback outside a
   git checkout, and `--ref` still defaults to `GITHUB_REF`.
9. **In a pull request's job the CLI holds the checkout to more**, since the server cannot
   check the commit. Both are refused, with what to check out:
   - a checkout that is the job's merge commit (`GITHUB_SHA` there), which is what
     `actions/checkout` leaves by default. Its files are the merge's, the base branch's
     changes included, so uploading it as the head would be wrong and uploading it as
     itself would help no one;
   - a checkout that is not the head the job was started for, `pull_request.head.sha` in
     the event payload GHE leaves on the runner (`GITHUB_EVENT_PATH`). A branch checked
     out by name after it moved on, or a commit the workflow made, is not that job's to
     upload. `--commit` naming the commit that is checked out overrides this, never the
     first.

   Neither applies to any other job: a merge commit pushed to `main` is an ordinary commit
   of `main`.

## Consequences

- What an Actions upload now means: the index of commit X on ref R came from a job GHE
  started for R, and, unless R is a pull request, for X. A branch can still index itself,
  and only itself.
- A pull request's snapshots are filed under `refs/pull/N/merge`, not under the branch's
  name. Navigation finds snapshots by commit, so an editor on the branch finds them all
  the same. Each push to the pull request supersedes the previous snapshot on that ref.
- A pull request's job can name a commit that is not its own. It cannot use that to
  replace another ref's snapshot (ADR 0026), but it can be the first to index a commit,
  until that commit's own job uploads and replaces it.
- Passing `--commit` or `--ref` in any other Actions job is refused unless it repeats what
  the job ran for. Re-indexing an older commit from Actions means running a job at that
  commit.
- `ref_protected` is not needed for any upload to be accepted. It is read for what the
  snapshot may replace (ADR 0026), so a token without it loses nothing but that.
- Any new field an upload declares about itself must be asked the same question: does the
  token already say it? If so the token's answer is the one that counts.
- Pinning uploads to a workflow file (`job_workflow_ref`) or an environment was not done.
  The claims are in the token if it is wanted later.
