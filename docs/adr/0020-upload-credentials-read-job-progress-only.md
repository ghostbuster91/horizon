# 0020: An upload credential reads its job's progress, never the snapshot

- **Status**: Accepted (and, since [0030](0030-skipping-an-upload-whose-snapshot-is-there.md),
  whether the upload it may make is already indexed)
- **Supersedes**: [0013](0013-private-repository-access.md) item 6 and
  [0015](0015-internal-repositories-for-signed-in-users.md) item 2, as far as a CI bearer
  reading "its own upload's job and snapshot"

## Context

A CI bearer is confined to `createIndexUpload`, `finalizeIndexUpload` and `ingestJob`
(`GraphQLApi.ciOperationGate`), and gets `RepoAccess.publicOnly`. ADR 0013 let it read its
own upload's job *and snapshot* through `IngestResolver`, which checks the credential
against the job's repository instead of against `RepoAccess`.

`IngestJob.snapshot` is a `Snapshot`, and a `Snapshot` leads to everything in it:
`snapshot → document(path) → text`. Nothing below the job checked access again
(`DocumentTextDataSource` carries `access` to keep batches apart, not to filter). So a
credential issued to *replace* a repository's index could *read* the repository, at any
commit Horizon still held, through one `ingestJob` query.

For an Actions OIDC token that is little: the job already has the checkout. For an upload
token it is not. An upload token is long-lived and may have no expiry, `ingestJob` checks
it alone (the GHE token ADR 0018 asks for is needed only by `createIndexUpload`), and job
ids are sequential. A leaked upload token was a read credential for every repository it
was bound to.

## Decision

1. **For a bearer, `IngestJob.snapshot` is always `null`.** `IngestResolver.toJob` takes the
   caller's identity. A bearer gets the job's `status`, `documentsIngested`, `attempts` and
   `lastError`; a human who may read the job's repository also gets the snapshot.
2. **This applies to both ways of getting a job**: `ingestJob(id)` and the job
   `finalizeIndexUpload` returns, which for a re-finalized upload can be one that has
   already finished.
3. **Nothing a shipped client uses is lost.** `horizon upload --wait` selects the four
   progress fields and never `snapshot`.

## Consequences

- An upload credential is write-only as far as repository content goes. What it still
  reveals is that a job exists for a repository it is bound to, and how far it got.
- Any new field on `IngestJob` must be asked the same question: does it lead to repository
  content? If so it is resolved for humans only.
- A CI job that wants to inspect what it uploaded must do so as a signed-in human, like
  everyone else.
