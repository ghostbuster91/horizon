# 0021: Between uploads, a repository's visibility can only tighten

- **Status**: Accepted (item 2's hiding of a renamed or transferred repository's row, and the last consequence, superseded by [0023](0023-a-repository-is-ghes-id-not-its-name.md): the row follows its repository by GHE's id)
- **Extends**: [0018](0018-repository-visibility-from-ghe.md), which decided where an
  upload gets a repository's visibility and left it unchanged until the next one

## Context

ADR 0018 made every upload record GHE's own answer for `repo.visibility`, and noted that "a
repository GHE makes private stops being visible on its next upload". Until then Horizon
kept showing it as it was. For a repository that uploads on every push that is minutes.
For one that has stopped building (archived, its CI removed, or simply quiet) there is no
next upload, and a repository made private on GHE stayed `internal` or `public` in Horizon
indefinitely.

Horizon cannot go and ask: it holds no GHE credential of its own (ADR 0014), and a signed-in
viewer's token can only speak for repositories that viewer can see.

A second, smaller hole was in the write path itself. The worker read `repo.visibility` when
it claimed a job and wrote it back through the same upsert an upload uses, so an ingest
could undo a change that landed between the two.

## Decision

1. **GHE tells Horizon, through its `repository` webhook.** `POST /webhooks/ghe`
   (`GheWebhookRoutes`), mounted only when `HORIZON_GHE_WEBHOOK_SECRET` is set. A delivery is
   accepted only if its `X-Hub-Signature-256` is the HMAC-SHA256 of the raw body under that
   secret, compared in constant time, before the body is parsed. The body is capped at
   1 MiB.
2. **A delivery can only hide.** For the repository it names, the visibility in the payload
   is recorded only if it is *more hidden* than what Horizon has
   (`RepoVisibility.tighten`: `public` < `internal` < `private`). A name GHE retired is
   hidden outright: the repository's own on `deleted`, its former one on `renamed` and
   `transferred`. It is never loosened, never renamed, never deleted.
3. **Why only hide.** A delivery is a signed body with no nonce or timestamp, so anyone who
   once captured one can send it again. Replaying a delivery that can only hide exposes
   nothing; replaying a `publicized` one, if it were honoured, would re-expose a repository
   made private since. Making a repository *more* visible stays what ADR 0018 made it: the
   act of an upload, which brings GHE's answer from a source it cannot replay.
4. **Every `repository` event is read, not only `privatized`.** Each carries the whole
   repository object. GHE's reference does not say which action a change between `private`
   and `internal` sends, so Horizon does not depend on it. The payload's visibility is read
   the way a REST answer's is (`GheRepositoryLookup.visibility`).
5. **Ingest no longer writes visibility.** `SnapshotWriter.upsertRepo` is the upload
   handshake's statement; ingest uses `resolveRepo`, which leaves an existing row's
   visibility alone.
6. **No expiry of unconfirmed visibility.** Hiding every repository that has not uploaded
   within some limit would bound how long a lost delivery goes unnoticed, and was
   considered and left out. It hides every repository that uploads less often than the
   limit, a library that only publishes releases among them, and those are the snapshots
   cross-repository resolution depends on most.

`RepoVisibility` (in `ingest`) holds the statements; `GheWebhook` (in `auth`) the signature
check and the payload.

## Consequences

- With the webhook configured, a repository made private, deleted, renamed or moved on GHE
  is hidden in Horizon within the time a delivery takes.
- A hidden repository comes back with its next upload, which records GHE's answer again.
  After a rename or transfer that upload must name the new repository, as ADR 0018 already
  required; until then the old row is hidden rather than stale.
- "Hidden" is `private`: visible to exactly the viewers whose GHE grants name it. For a
  repository GHE really made private those are the right people; for a retired name it is
  nobody.
- **The webhook is the only thing that notices a change between uploads.** Without
  `HORIZON_GHE_WEBHOOK_SECRET`, ADR 0018's behaviour stands: a repository keeps its
  recorded visibility until it uploads again. GHE does not redeliver a failed delivery on
  its own, so one lost while Horizon was down also leaves that repository stale until its
  next upload, or until an operator redelivers it from GHE's delivery log.
- The webhook needs GHE able to reach Horizon, and one more secret to keep. On GHE Server a
  global (enterprise) webhook covers every organization; `transferred` is delivered only
  to the account receiving the repository.
- A recreated repository under a retired name is still the same `repo` row, since a row's
  identity is its name. A viewer granted the new repository sees the old row's snapshots
  until uploads replace them. Closing that needs GHE's repository id on the row.
- New code that writes `repo.visibility` must be either an upload recording GHE's answer or
  a statement that can only hide.
