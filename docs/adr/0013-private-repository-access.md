# 0013: Private repositories, from GHE grants resolved once per request

- **Status**: Accepted (replaces ADR 0007 item 3's Caffeine cache and per-repository check; item 6's read of the snapshot superseded by [0020](0020-upload-credentials-read-job-progress-only.md); item 1's grants by `owner/name` by [0023](0023-a-repository-is-ghes-id-not-its-name.md), which grants by GHE's repository id)

## Context

ADR 0007 decided that `private` repositories are checked against GHE as the viewer, and
cached. That check was never built: every statement filtered `repo.visibility <> 'private'`,
so a private repository could be uploaded and ingested but nobody could ever see it.

Two constraints shape how it can be built. Spec §5 requires filtering in SQL, counts
included, so the ACL cannot be a predicate applied to rows after the fact. And a document
view fans out into thousands of batched lookups (`DataSource`s), so it cannot ask GHE once
per repository it touches.

## Decision

1. **One answer per request, before any resolver runs.** `http/ViewerLayer` resolves the
   viewer's `RepoAccess` together with their identity and puts it in `ViewerContext`.
   `RepoAccess` is the set of private `repo` ids the viewer may read: Horizon's private
   repositories whose lowercase `owner/name` GHE grants to the viewer. Only a signed-in
   human gets any. When Horizon has no private repository, GHE is not asked.
2. **GHE grants come from `GET /user/repos?visibility=private`** (`auth.GheRepositories`),
   paged at 100 and capped at 100 pages. The REST endpoint, not GraphQL's
   `viewer.repositories`, because its default affiliation already covers owner,
   collaborator and organization member (team grants included). An organization
   enforcing SAML SSO the token was not authorized for is omitted by GHE, which denies.
3. **Cached per user, failing closed** (`auth.RepoGrants`): a `Ref` of per-user entries,
   each holding a `Deferred` so concurrent requests share one GHE call. Entries live 5
   minutes. A failed or timed-out call (10 s) answers "no private repositories" and is
   kept for 30 seconds only. No Caffeine: cats-effect primitives are enough for this.
4. **SQL filtering is one fragment.** `RepoAccess.visible(alias)` renders
   `(alias.visibility <> 'private' OR alias.id = ANY($ids))`. Every statement that used to
   hardcode `visibility <> 'private'` takes the request's `RepoAccess` as a parameter
   instead.
5. **Batched requests carry the access.** Every `DataSource` request has an `access`
   field and every batch groups by it. Batches do not cross requests today, but nothing
   then depends on that staying true.
6. **CI is unchanged.** A bearer gets `RepoAccess.publicOnly`. It reads its own upload's
   job and snapshot through `IngestResolver`, which checks the credential against the
   repository rather than against `RepoAccess`.

## Consequences

- A revoked GHE grant stays visible for up to 5 minutes. A revoked Horizon session is
  still immediate.
- Each signed-in request costs one extra query (`repo WHERE visibility = 'private'`), plus
  a GHE call per user per 5 minutes once a private repository exists.
- A viewer with more than 10 000 private repositories on GHE may see fewer than they can
  read. Never more.
- Any new statement reading repository, snapshot, symbol or job data must filter with
  `RepoAccess.visible`. Any new `DataSource` must carry `access` in its request.
- The git mirror token (`HORIZON_GIT_TOKEN`) must be able to clone the private
  repositories, or their ingest fails at the mirror fetch.
- `internal` repositories are still not checked per user, including for anonymous
  persisted-query callers. On a GHE where some users should not see them, that is a gap.
  *Closed by [0015](0015-internal-repositories-for-signed-in-users.md): internal
  repositories need a signed-in human.*
