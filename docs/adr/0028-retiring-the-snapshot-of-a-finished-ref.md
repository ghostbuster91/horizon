# 0028: The last snapshot of a ref that stops uploading is retired

- **Status**: Accepted
- **Extends**: [0005](0005-consumption-driven-retention-and-gc.md), which drops a
  `branch_head` snapshot only once it is `superseded`, and
  [0021](0021-visibility-between-uploads.md), whose webhook read `repository` events only

## Context

A snapshot is superseded by a newer one on its own ref and by nothing else
(`supersedePrevious`), and `SnapshotGc` deletes only superseded snapshots. So the last
snapshot of a ref that never uploads again stays `ready` for good: a merged or closed pull
request's, a deleted branch's. That was already true of branches. Indexing every pull
request (ADR 0025) multiplies it, since every pull request ends.

ADR 0027 took such snapshots out of references across repositories. What they still cost:

- their rows and objects, a whole copy of the repository each;
- releases: release GC keeps a release while any `ready` snapshot consumes it (ADR 0005),
  so a merged pull request that depended on `lib 1.0.4` kept that release indefinitely;
- they are still listed and still answered from when asked for by commit.

Horizon cannot ask GHE whether a ref still exists: it holds no GHE credential (ADR 0014).

## Decision

1. **Retiring a snapshot is marking it `superseded`.** Every read already leaves a
   superseded snapshot out, and `SnapshotGc`'s existing sweep deletes a superseded
   `branch_head` off the default branch with its objects. Nothing new deletes.
2. **GHE says when a ref is finished, through the webhook** (`POST /webhooks/ghe`,
   ADR 0021). Two more events are read:
   - `pull_request` with the action `closed`, which GHE sends for a merged pull request
     and an abandoned one alike: `refs/pull/N/merge` is retired;
   - `delete` with `ref_type` `branch`: `refs/heads/<branch>` is retired. The ref is read
     bare or in full. A deleted tag retires nothing: a release goes when nothing depends
     on it (ADR 0005), not when its tag does.

   The row is found as a `repository` delivery's is (ADR 0023): by GHE's id, and by name
   only when no row has that id, which then reaches only a row that has none.
3. **This keeps to "a delivery can only take away"** (ADR 0021 item 3). A delivery
   replayed after the pull request was reopened, or the branch recreated, costs that ref
   its snapshot until its next upload. Meanwhile an editor on that branch answers from the
   nearest ancestor commit that is still indexed, and has no cross-repository navigation
   if there is none (ADR 0010); an agent falls back to the default branch (ADR 0011).
4. **An idle limit stands behind the webhook**, because the webhook is optional and GHE
   does not redeliver a lost delivery. `SnapshotGc` retires a `ready` `branch_head` that
   was indexed more than `HORIZON_GC_BRANCH_IDLE_RETENTION` ago (30 days) and has had
   nothing newer on its ref since. A ref still being worked on uploads again well within
   that.
5. **Three kinds of snapshot are never retired for being idle, and the first two not by a
   delivery either:**
   - the default branch's head. It is what the repository is to every other one
     (ADR 0027), and a quiet library's is rightly months old. This is the case ADR 0021
     item 6 refused an expiry over, and it is exempt here;
   - a `release`;
   - a snapshot uploaded from a ref GHE protects (`from_protected_ref`, ADR 0026): a
     maintenance branch such as `release/1.x` is quiet for long stretches and still
     somebody's checkout. GHE deleting the branch does retire it.
6. **The limit is from `indexed_at`.** An upload that ADR 0026 turns away, because the
   commit's snapshot stands, does not refresh it.

`GheWebhook` (in `auth`) reads the two events as a `GheRefGone`; `RefRetirement` (in
`ingest`) holds the webhook's statements, `SnapshotGc` the idle one.

## Consequences

- With the webhook configured, a merged pull request's snapshot is gone within one GC
  pass of the merge. Without it, or for a lost delivery, within the idle limit plus one
  pass.
- A release is no longer kept alive by pull requests that have ended.
- A pull request open for longer than the limit without a push loses its snapshot, and so
  does an unprotected long-lived branch that goes quiet, with what item 3 says that means
  for an editor on it. Either gets it back with its next upload; protecting the branch on
  GHE exempts it.
- A snapshot from a protected ref is retired only by GHE deleting the branch. Without the
  webhook it stays, as every such snapshot did before.
- The webhook must be subscribed to *Pull requests* and *Branch or tag deletion* as well
  as *Repositories*. `pull_request` deliveries are frequent and larger than `repository`
  ones, and each is verified and parsed before all but the closing one is dropped.
- A pull request closed while its last upload is still being ingested keeps that
  snapshot: the delivery finds nothing `ready` to retire, and the ingest then finishes.
  The idle limit collects it.
- The default branch is `repo.default_branch`, which an Actions upload still declares
  (ADR 0027). A repository whose workflow names the wrong one has its real default
  branch treated as any other branch here: retired when idle, or when a delivery names it.
- Anything new that keeps a snapshot `ready` without an upload on its ref has to say when
  it ends.
